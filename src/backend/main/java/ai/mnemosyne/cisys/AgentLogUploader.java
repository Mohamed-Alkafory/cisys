/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.io.IOException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Buffers build output into fixed-size chunks and uploads them in order. It honours the server's
 * Retry-After, recovers from a lost response when the server already has the chunk, and stops after
 * the first unrecoverable error so the build is never blocked by logging. Retries are bounded and
 * stop promptly when the build is cancelled or the thread is interrupted, while a cancelled build
 * can still flush its final log lines.
 */
final class AgentLogUploader {
  interface Sink {
    long upload(long offset, String sha256, byte[] data) throws Exception;
  }

  static final int MAX_ATTEMPTS = 5;
  private static final long RETRY_POLL_MILLIS = 100L;

  private final Sink sink;
  private final int chunkBytes;
  private final int maxAttempts;
  private final AgentCancellation cancellation;
  private byte[] buffer = new byte[0];
  private long offset;
  private Throwable failure;

  AgentLogUploader(Sink sink, int chunkBytes, long initialOffset) {
    this(sink, chunkBytes, initialOffset, null);
  }

  AgentLogUploader(Sink sink, int chunkBytes, long initialOffset, AgentCancellation cancellation) {
    this(sink, chunkBytes, initialOffset, cancellation, MAX_ATTEMPTS);
  }

  AgentLogUploader(
      Sink sink,
      int chunkBytes,
      long initialOffset,
      AgentCancellation cancellation,
      int maxAttempts) {
    this.sink = sink;
    this.chunkBytes = Math.max(1, chunkBytes);
    this.offset = Math.max(0, initialOffset);
    this.maxAttempts = Math.max(1, maxAttempts);
    this.cancellation = cancellation;
  }

  synchronized void append(byte[] bytes, int off, int len) {
    if (failure != null || len <= 0) {
      return;
    }
    byte[] next = Arrays.copyOf(buffer, buffer.length + len);
    System.arraycopy(bytes, off, next, buffer.length, len);
    buffer = next;
    uploadFullChunks();
  }

  synchronized void flush() {
    if (failure != null) {
      return;
    }
    uploadFullChunks();
    if (buffer.length > 0 && failure == null) {
      byte[] data = buffer;
      buffer = new byte[0];
      try {
        upload(data);
      } catch (Exception e) {
        failure = e;
      }
    }
  }

  synchronized Throwable failure() {
    return failure;
  }

  synchronized long uploadedBytes() {
    return offset;
  }

  private void uploadFullChunks() {
    while (buffer.length >= chunkBytes && failure == null) {
      byte[] data = Arrays.copyOf(buffer, chunkBytes);
      buffer = Arrays.copyOfRange(buffer, chunkBytes, buffer.length);
      try {
        upload(data);
      } catch (Exception e) {
        failure = e;
      }
    }
  }

  private void upload(byte[] data) throws Exception {
    String sha = sha256(data);
    for (int attempt = 1; ; attempt++) {
      ensureNotInterrupted();
      try {
        offset = sink.upload(offset, sha, data);
        return;
      } catch (AgentTransport.Gap gap) {
        if (gap.expectedOffset == offset + data.length) {
          // The server already stored this chunk; the previous response was lost.
          offset += data.length;
          return;
        }
        // Any other expected offset (including the unchanged offset) cannot be recovered by
        // resending the same chunk forever.
        throw gap;
      } catch (AgentTransport.Retry retry) {
        ensureRetryAllowed();
        if (attempt >= maxAttempts) {
          throw retry;
        }
        waitForRetry(retry.seconds);
      } catch (AgentTransport.Fatal fatal) {
        if (cancellation != null) {
          cancellation.requestCancel();
        }
        throw fatal;
      }
    }
  }

  private void waitForRetry(long seconds) throws Exception {
    long remainingMillis = Math.max(1, seconds) * 1000L;
    while (remainingMillis > 0) {
      ensureRetryAllowed();
      long wait = Math.min(remainingMillis, RETRY_POLL_MILLIS);
      try {
        Thread.sleep(wait);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw e;
      }
      remainingMillis -= wait;
    }
    ensureRetryAllowed();
  }

  private void ensureRetryAllowed() throws IOException, InterruptedException {
    ensureNotInterrupted();
    if (cancellation != null && cancellation.isCancelled()) {
      throw new IOException("The log upload was cancelled");
    }
  }

  private static void ensureNotInterrupted() throws InterruptedException {
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException("The log upload was interrupted");
    }
  }

  static String sha256(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
