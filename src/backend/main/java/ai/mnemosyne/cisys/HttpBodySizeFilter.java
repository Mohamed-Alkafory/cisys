/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Caps request bodies outside the builder API. The process-wide Quarkus limit must stay above the
 * largest artifact archive, so this filter restores a small default for every other endpoint before
 * its body is deserialized. The builder API keeps its own per-endpoint caps in {@link
 * BuilderAuthFilter}.
 *
 * <p>A request without {@code Content-Length} may be a bodyless action, such as build cancellation,
 * or a streamed body. Bodyless requests are valid, so instead of rejecting every unknown length the
 * entity stream is counted while it is read and the request is rejected when it passes the cap.
 */
@Provider
@Priority(Priorities.AUTHENTICATION - 100)
public class HttpBodySizeFilter implements ContainerRequestFilter {
  @ConfigProperty(name = "cisys.http.max-body-bytes", defaultValue = "2097152")
  long maxBodyBytes;

  @Override
  public void filter(ContainerRequestContext context) {
    String path = context.getUriInfo().getPath();
    if (!path.startsWith("/")) {
      path = "/" + path;
    }
    if (path.equals("/api/builder") || path.startsWith("/api/builder/")) {
      return;
    }
    if (!hasBody(context.getMethod())) {
      return;
    }
    Long length;
    try {
      length = contentLength(context);
    } catch (IllegalArgumentException e) {
      context.abortWith(invalidLength());
      return;
    }
    if (length != null && length > maxBodyBytes) {
      context.abortWith(tooLarge());
      return;
    }
    if (length == null) {
      InputStream entity = context.getEntityStream();
      if (entity != null) {
        context.setEntityStream(new CappedInputStream(entity, maxBodyBytes));
      }
    }
  }

  /**
   * Parses Content-Length as a 64-bit value, because {@link ContainerRequestContext#getLength()} is
   * an int and returns -1 for a valid length above 2 GiB. Returns null when the header is absent;
   * rejects negative, malformed, repeated or comma-combined values.
   */
  static Long contentLength(ContainerRequestContext context) {
    java.util.List<String> values = null;
    for (var entry : context.getHeaders().entrySet()) {
      if ("Content-Length".equalsIgnoreCase(entry.getKey())) {
        values = entry.getValue();
        break;
      }
    }
    if (values == null || values.isEmpty()) {
      return null;
    }
    if (values.size() != 1) {
      throw new IllegalArgumentException("Multiple Content-Length headers");
    }
    String raw = values.get(0);
    if (raw == null || raw.isBlank() || raw.indexOf(',') >= 0) {
      throw new IllegalArgumentException("Invalid Content-Length");
    }
    long value;
    try {
      value = Long.parseLong(raw.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid Content-Length", e);
    }
    if (value < 0) {
      throw new IllegalArgumentException("Negative Content-Length");
    }
    return value;
  }

  private static Response invalidLength() {
    return Response.status(400)
        .type(MediaType.APPLICATION_JSON)
        .entity(Map.of("error", "The Content-Length header is invalid"))
        .build();
  }

  private static boolean hasBody(String method) {
    return "POST".equalsIgnoreCase(method)
        || "PUT".equalsIgnoreCase(method)
        || "PATCH".equalsIgnoreCase(method);
  }

  private static Response tooLarge() {
    return Response.status(413)
        .type(MediaType.APPLICATION_JSON)
        .entity(Map.of("error", "The request body is too large"))
        .build();
  }

  /** Counts the bytes of a streamed body and refuses to read past the cap. */
  private static final class CappedInputStream extends InputStream {
    private final InputStream delegate;
    private final long max;
    private long consumed;

    private CappedInputStream(InputStream delegate, long max) {
      this.delegate = delegate;
      this.max = max;
    }

    @Override
    public int read() throws IOException {
      int value = delegate.read();
      if (value >= 0) {
        count(1);
      }
      return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      int read = delegate.read(bytes, offset, length);
      if (read > 0) {
        count(read);
      }
      return read;
    }

    @Override
    public long skip(long requested) throws IOException {
      long skipped = delegate.skip(requested);
      if (skipped > 0) {
        count(skipped);
      }
      return skipped;
    }

    @Override
    public int available() throws IOException {
      return delegate.available();
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }

    private void count(long bytes) {
      consumed += bytes;
      if (consumed > max) {
        throw new WebApplicationException(tooLarge());
      }
    }
  }
}
