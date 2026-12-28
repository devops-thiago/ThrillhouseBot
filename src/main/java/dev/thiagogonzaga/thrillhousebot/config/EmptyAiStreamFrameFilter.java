/*
 * Copyright 2026 Thiago Gonzaga
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.thiagogonzaga.thrillhousebot.config;

import io.quarkiverse.langchain4j.openai.common.OpenAiRestApi;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpFrame;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.StreamPriority;
import io.vertx.core.net.NetSocket;
import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ResteasyReactiveClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ResteasyReactiveClientResponseFilter;

/**
 * Drops payload-less server-sent event blocks from the AI provider's streaming response before they
 * reach RESTEasy Reactive's {@code SseParser}.
 *
 * <p>During long reasoning pauses providers emit keep-alive frames — a comment ({@code : ping},
 * {@code : keep-alive}, {@code : OPENROUTER PROCESSING}), a bare {@code data:} with nothing after
 * it, or a stray blank line. {@code SseParser} dispatches each of those as an {@code
 * InboundSseEvent} whose data is the empty string, and quarkus-langchain4j's {@code
 * OpenAiRestApi.DoneFilter} only drops {@code [DONE]}. Because the streaming chat model reads
 * {@link OpenAiRestApi#streamingChatCompletionRaw} as raw {@code SseEvent<String>} items and parses
 * each event's payload directly with Jackson instead of going through the REST client reader chain,
 * a {@code ReaderInterceptor} (#552) can no longer skip them — the empty payload fails the whole
 * stream with {@code MismatchedInputException: No content to map due to end-of-input} (#1935).
 *
 * <p>This filter runs early on the response chain — ahead of user-priority response filters and
 * before {@code MultiInvoker} attaches {@code SseParser} to the paused Vert.x {@link
 * HttpClientResponse}. For successful {@code text/event-stream} responses from {@link
 * OpenAiRestApi} only, it wraps the underlying response (preserving any status, reason phrase, and
 * header updates already applied by higher-priority response filters) so incoming byte chunks pass
 * through {@link SseFrameFilter}, forwarding only complete SSE blocks that carry at least one
 * non-blank {@code data:} field. Every non-blank frame — including malformed JSON — passes through
 * unchanged so real failures still fail the stream; non-SSE responses, non-200 responses, and every
 * other REST client are left untouched.
 */
@Provider
@ConstrainedTo(RuntimeType.CLIENT)
@Priority(EmptyAiStreamFrameFilter.PRIORITY)
public class EmptyAiStreamFrameFilter implements ResteasyReactiveClientResponseFilter {

  /**
   * Client response filters run in descending {@link Priority} order (Jakarta REST §6.6), so {@code
   * Priorities.USER + 100} runs ahead of user-priority response filters and before {@code
   * MultiInvoker} attaches {@code SseParser}.
   */
  static final int PRIORITY = Priorities.USER + 100;

  @Override
  public void filter(
      ResteasyReactiveClientRequestContext requestContext, ClientResponseContext responseContext) {
    if (responseContext.getStatus() != Response.Status.OK.getStatusCode()
        || !MediaType.SERVER_SENT_EVENTS_TYPE.isCompatible(responseContext.getMediaType())) {
      return;
    }
    var restContext = requestContext.unwrap(RestClientRequestContext.class);
    if (restContext == null || !isOpenAiClient(restContext)) {
      return;
    }
    var raw = restContext.getVertxClientResponse();
    if (raw == null || raw instanceof FilteringHttpClientResponse) {
      return;
    }
    int status = restContext.getResponseStatus();
    String reasonPhrase = restContext.getResponseReasonPhrase();
    var headers = restContext.getResponseHeaders();
    restContext.initialiseResponse(new FilteringHttpClientResponse(raw));
    restContext.setResponseStatus(status);
    restContext.setResponseReasonPhrase(reasonPhrase);
    if (headers != null) {
      restContext.setResponseHeaders(headers);
    }
  }

  private static boolean isOpenAiClient(RestClientRequestContext restContext) {
    var method = restContext.getInvokedMethod();
    return method != null && method.getDeclaringClass() == OpenAiRestApi.class;
  }

  /**
   * Stateful SSE wire filter that buffers one event block at a time and emits only blocks carrying
   * at least one non-blank {@code data:} line. Handles LF, CRLF, and CR line endings, UTF-8 BOM at
   * stream start, and arbitrary chunk splits across TCP packets.
   */
  static final class SseFrameFilter {

    private static final byte CR = '\r';
    private static final byte LF = '\n';
    private static final byte COLON = ':';
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    private static final byte[] DATA_PREFIX = {'d', 'a', 't', 'a', ':'};

    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final ByteArrayOutputStream block = new ByteArrayOutputStream();
    private boolean firstLine = true;
    private boolean skipNextLf;
    private boolean blockHasData;

    /**
     * Feeds a raw wire chunk and returns the filtered SSE bytes ready to pass to {@code SseParser},
     * or an empty array when the chunk completed no block with non-blank data.
     */
    byte[] filter(byte[] chunk) {
      var out = new ByteArrayOutputStream();
      for (byte b : chunk) {
        if (skipNextLf) {
          skipNextLf = false;
          if (b == LF) {
            continue;
          }
        }
        if (b == CR) {
          skipNextLf = true;
          finishLine(out);
        } else if (b == LF) {
          finishLine(out);
        } else {
          line.write(b);
        }
      }
      return out.toByteArray();
    }

    private void finishLine(ByteArrayOutputStream out) {
      byte[] raw = line.toByteArray();
      line.reset();

      int start = 0;
      if (firstLine) {
        firstLine = false;
        if (raw.length >= UTF8_BOM.length
            && Arrays.equals(raw, 0, UTF8_BOM.length, UTF8_BOM, 0, UTF8_BOM.length)) {
          start = UTF8_BOM.length;
        }
      }

      int len = raw.length - start;
      if (len == 0) {
        if (blockHasData) {
          block.write(LF);
          out.writeBytes(block.toByteArray());
        }
        block.reset();
        blockHasData = false;
        return;
      }

      if (raw[start] == COLON) {
        return;
      }

      block.write(raw, start, len);
      block.write(LF);
      if (!blockHasData && isNonBlankDataLine(raw, start, raw.length)) {
        blockHasData = true;
      }
    }

    private static boolean isNonBlankDataLine(byte[] raw, int start, int end) {
      if (end - start <= DATA_PREFIX.length
          || !Arrays.equals(
              raw, start, start + DATA_PREFIX.length, DATA_PREFIX, 0, DATA_PREFIX.length)) {
        return false;
      }
      return !new String(
              raw,
              start + DATA_PREFIX.length,
              end - (start + DATA_PREFIX.length),
              StandardCharsets.UTF_8)
          .isBlank();
    }
  }

  /**
   * Delegating {@link HttpClientResponse} that runs incoming body buffers through {@link
   * SseFrameFilter} before delivering them to the installed chunk handler, replenishing demand via
   * {@link HttpClientResponse#fetch(long)} whenever a chunk yields no output.
   */
  static final class FilteringHttpClientResponse implements HttpClientResponse {

    private final HttpClientResponse delegate;

    FilteringHttpClientResponse(HttpClientResponse delegate) {
      this.delegate = delegate;
    }

    @Override
    public HttpClientResponse handler(Handler<Buffer> handler) {
      if (handler == null) {
        return chain(delegate.handler(null));
      }
      var filter = new SseFrameFilter();
      return chain(
          delegate.handler(
              buffer -> {
                byte[] filtered = filter.filter(buffer.getBytes());
                if (filtered.length > 0) {
                  handler.handle(Buffer.buffer(filtered));
                } else {
                  var _ = delegate.fetch(1);
                }
              }));
    }

    @Override
    public HttpClientResponse fetch(long amount) {
      return chain(delegate.fetch(amount));
    }

    @Override
    public HttpClientResponse resume() {
      return chain(delegate.resume());
    }

    @Override
    public HttpClientResponse pause() {
      return chain(delegate.pause());
    }

    @Override
    public HttpClientResponse exceptionHandler(Handler<Throwable> handler) {
      return chain(delegate.exceptionHandler(handler));
    }

    @Override
    public HttpClientResponse endHandler(Handler<Void> endHandler) {
      return chain(delegate.endHandler(endHandler));
    }

    @Override
    public HttpClientResponse customFrameHandler(Handler<HttpFrame> handler) {
      return chain(delegate.customFrameHandler(handler));
    }

    @Override
    public HttpClientResponse streamPriorityHandler(Handler<StreamPriority> handler) {
      return chain(delegate.streamPriorityHandler(handler));
    }

    private HttpClientResponse chain(HttpClientResponse result) {
      return result == delegate ? this : result;
    }

    @Override
    public HttpVersion version() {
      return delegate.version();
    }

    @Override
    public int statusCode() {
      return delegate.statusCode();
    }

    @Override
    public String statusMessage() {
      return delegate.statusMessage();
    }

    @Override
    public MultiMap headers() {
      return delegate.headers();
    }

    @Override
    public String getHeader(String headerName) {
      return delegate.getHeader(headerName);
    }

    @Override
    public String getHeader(CharSequence headerName) {
      return delegate.getHeader(headerName);
    }

    @Override
    public List<String> cookies() {
      return delegate.cookies();
    }

    @Override
    public NetSocket netSocket() {
      return delegate.netSocket();
    }

    @Override
    public String getTrailer(String trailerName) {
      return delegate.getTrailer(trailerName);
    }

    @Override
    public MultiMap trailers() {
      return delegate.trailers();
    }

    @Override
    public Future<Buffer> body() {
      return delegate.body();
    }

    @Override
    public Future<Void> end() {
      return delegate.end();
    }

    @Override
    public HttpClientRequest request() {
      return delegate.request();
    }
  }
}
