/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AgentLogUploaderTest {
  private record Chunk(long offset, String sha, byte[] data) {}

  private static final class FakeSink implements AgentLogUploader.Sink {
    final List<Chunk> chunks = new ArrayList<>();
    long offset;

    @Override
    public long upload(long offset, String sha256, byte[] data) {
      chunks.add(new Chunk(offset, sha256, data));
      this.offset = offset + data.length;
      return this.offset;
    }
  }

  @Test
  void buffersIntoOrderedChunksWithChecksums() {
    FakeSink sink = new FakeSink();
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] text = "abcdefghij".getBytes(StandardCharsets.UTF_8);
    uploader.append(text, 0, text.length);
    uploader.flush();

    assertEquals(List.of(0L, 4L, 8L), sink.chunks.stream().map(Chunk::offset).toList());
    assertEquals("abcd", new String(sink.chunks.get(0).data(), StandardCharsets.UTF_8));
    assertEquals("ij", new String(sink.chunks.get(2).data(), StandardCharsets.UTF_8));
    for (Chunk chunk : sink.chunks) {
      assertEquals(AgentLogUploader.sha256(chunk.data()), chunk.sha());
    }
    assertEquals(10, uploader.uploadedBytes());
    assertNull(uploader.failure());
  }

  @Test
  void aLostResponseAfterTheServerStoredTheChunkIsTreatedAsSuccess() {
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          throw new AgentTransport.Gap(offset + data.length);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertNull(uploader.failure());
    assertEquals(4, uploader.uploadedBytes());
  }

  @Test
  void aRetryAfterIsWaitedOutAndThenResentAtTheSameOffset() {
    List<Long> offsets = new ArrayList<>();
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          offsets.add(offset);
          if (offsets.size() == 1) {
            throw new AgentTransport.Retry(0);
          }
          return offset + data.length;
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertEquals(List.of(0L, 0L), offsets);
    assertEquals(4, uploader.uploadedBytes());
  }

  @Test
  void anUnrecoverableGapIsReportedAsAFailure() {
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          throw new AgentTransport.Gap(99);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertTrue(uploader.failure() instanceof AgentTransport.Gap);
  }

  @Test
  void anUnchangedExpectedOffsetIsReportedAsAFailureWithoutSpinning() {
    java.util.concurrent.atomic.AtomicInteger attempts =
        new java.util.concurrent.atomic.AtomicInteger();
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          attempts.incrementAndGet();
          throw new AgentTransport.Gap(offset);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertTrue(uploader.failure() instanceof AgentTransport.Gap);
    assertEquals(1, attempts.get(), "the uploader must not spin resending the same chunk");
  }

  @Test
  void resumingStartsAtTheServersExistingOffset() {
    FakeSink sink = new FakeSink();
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 12);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertEquals(12L, sink.chunks.get(0).offset());
    assertEquals(16, uploader.uploadedBytes());
  }

  @Test
  void retryAttemptsAreBounded() {
    AtomicInteger attempts = new AtomicInteger();
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          attempts.incrementAndGet();
          throw new AgentTransport.Retry(0);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0, null, 3);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertEquals(3, attempts.get(), "the uploader must stop after the attempt bound");
    assertInstanceOf(AgentTransport.Retry.class, uploader.failure());
    assertEquals(0, uploader.uploadedBytes());
  }

  @Test
  void cancellationStillUploadsTheFinalFlush() {
    AgentCancellation cancellation = new AgentCancellation(1);
    cancellation.requestCancel();
    FakeSink sink = new FakeSink();
    AgentLogUploader uploader = new AgentLogUploader(sink, 64, 0, cancellation);
    byte[] data = "Build cancelled\n".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertNull(uploader.failure());
    assertEquals(1, sink.chunks.size());
    assertEquals(data.length, uploader.uploadedBytes());
    assertEquals(
        "Build cancelled\n", new String(sink.chunks.get(0).data(), StandardCharsets.UTF_8));
  }

  @Test
  void cancellationStopsDuringARetryWait() {
    AgentCancellation cancellation = new AgentCancellation(1);
    AtomicInteger attempts = new AtomicInteger();
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          attempts.incrementAndGet();
          throw new AgentTransport.Retry(30);
        };
    Thread canceller =
        new Thread(() -> {
          try {
            Thread.sleep(150);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          cancellation.requestCancel();
        });
    canceller.setDaemon(true);
    canceller.start();
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0, cancellation);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        Duration.ofSeconds(3),
        () -> {
          uploader.append(data, 0, data.length);
          uploader.flush();
        });
    assertEquals(1, attempts.get(), "cancellation must stop the retry loop");
    IOException failure = assertInstanceOf(IOException.class, uploader.failure());
    assertTrue(failure.getMessage().contains("cancelled"), failure.getMessage());
  }

  @Test
  void cancellationDuringTheFinalAttemptIsReportedAsCancelled() {
    AgentCancellation cancellation = new AgentCancellation(1);
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          cancellation.requestCancel();
          throw new AgentTransport.Retry(0);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0, cancellation, 1);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    IOException failure = assertInstanceOf(IOException.class, uploader.failure());
    assertTrue(failure.getMessage().contains("cancelled"), failure.getMessage());
  }

  @Test
  void interruptionStopsDuringARetryWaitAndIsPreserved() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          entered.countDown();
          throw new AgentTransport.Retry(30);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    AtomicBoolean interrupted = new AtomicBoolean();
    Thread worker =
        new Thread(() -> {
          byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
          uploader.append(data, 0, data.length);
          uploader.flush();
          interrupted.set(Thread.currentThread().isInterrupted());
        });
    worker.start();
    assertTrue(entered.await(2, TimeUnit.SECONDS));
    worker.interrupt();
    worker.join(2000);
    assertFalse(worker.isAlive(), "an interrupted retry wait must return promptly");
    assertInstanceOf(InterruptedException.class, uploader.failure());
    assertTrue(interrupted.get(), "the interrupt flag must be restored");
  }

  @Test
  void aFatalUploadCancelsTheBuild() {
    AgentCancellation cancellation = new AgentCancellation(1);
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          throw new AgentTransport.Fatal(404, "The build is gone");
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0, cancellation);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertTrue(uploader.failure() instanceof AgentTransport.Fatal);
    assertTrue(cancellation.isCancelled(), "a fatal log rejection must cancel the build");
  }
}
