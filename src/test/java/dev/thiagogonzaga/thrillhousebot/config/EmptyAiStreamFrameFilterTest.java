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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.model.openai.internal.chat.ChatCompletionRequest;
import dev.thiagogonzaga.thrillhousebot.config.EmptyAiStreamFrameFilter.FilteringHttpClientResponse;
import dev.thiagogonzaga.thrillhousebot.config.EmptyAiStreamFrameFilter.SseFrameFilter;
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
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.jboss.resteasy.reactive.client.impl.RestClientRequestContext;
import org.jboss.resteasy.reactive.client.spi.ClientRestHandler;
import org.jboss.resteasy.reactive.client.spi.ResteasyReactiveClientRequestContext;
import org.jboss.resteasy.reactive.common.jaxrs.ConfigurationImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class EmptyAiStreamFrameFilterTest {

  private final EmptyAiStreamFrameFilter filter = new EmptyAiStreamFrameFilter();

  @Test
  void priorityRunsAheadOfUserPriorityResponseFilters() {
    assertEquals(Priorities.USER + 100, EmptyAiStreamFrameFilter.PRIORITY);
    assertEquals(
        EmptyAiStreamFrameFilter.PRIORITY,
        EmptyAiStreamFrameFilter.class.getAnnotation(Priority.class).value());
  }

  @Test
  void wrapsOpenAiEventStreamResponseAndSkipsHeaderRestoreWhenNull() throws Exception {
    var restContext = mock(RestClientRequestContext.class);
    var raw = mock(HttpClientResponse.class);
    when(restContext.getInvokedMethod()).thenReturn(openAiStreamingRawMethod());
    when(restContext.getVertxClientResponse()).thenReturn(raw);
    when(restContext.getResponseStatus()).thenReturn(200);
    when(restContext.getResponseReasonPhrase()).thenReturn("OK");
    when(restContext.getResponseHeaders()).thenReturn(null);

    filter.filter(
        requestContextReturning(restContext),
        responseContext(200, MediaType.valueOf("text/event-stream; charset=utf-8")));

    var captor = ArgumentCaptor.forClass(HttpClientResponse.class);
    var order = inOrder(restContext);
    order.verify(restContext).initialiseResponse(captor.capture());
    order.verify(restContext).setResponseStatus(200);
    order.verify(restContext).setResponseReasonPhrase("OK");
    verify(restContext, never()).setResponseHeaders(any());
    assertInstanceOf(FilteringHttpClientResponse.class, captor.getValue());
  }

  @Test
  void preservesStatusReasonPhraseAndHeadersModifiedByEarlierResponseFilter() throws Exception {
    var raw = mock(HttpClientResponse.class);
    when(raw.statusCode()).thenReturn(202);
    when(raw.statusMessage()).thenReturn("Accepted");
    when(raw.headers())
        .thenReturn(
            MultiMap.caseInsensitiveMultiMap()
                .add("Content-Type", "text/event-stream; charset=utf-8")
                .add("X-Keep", "raw")
                .add("X-Drop", "remove-me"));

    var restContext =
        new RestClientRequestContext(
            null,
            null,
            "POST",
            null,
            new ConfigurationImpl(RuntimeType.CLIENT),
            null,
            null,
            null,
            false,
            Map.of(RestClientRequestContext.INVOKED_METHOD_PROP, openAiStreamingRawMethod()),
            new ClientRestHandler[0],
            new ClientRestHandler[0],
            new ClientRestHandler[0],
            null);
    restContext.initialiseResponse(raw);

    var responseContext = restContext.getOrCreateClientResponseContext();
    responseContext.setStatusInfo(
        new Response.StatusType() {
          @Override
          public int getStatusCode() {
            return 200;
          }

          @Override
          public Response.Status.Family getFamily() {
            return Response.Status.Family.SUCCESSFUL;
          }

          @Override
          public String getReasonPhrase() {
            return "Custom OK";
          }
        });
    responseContext.getHeaders().putSingle("X-Keep", "mutated");
    responseContext.getHeaders().add("X-Added", "v1");
    responseContext.getHeaders().add("X-Added", "v2");
    responseContext.getHeaders().remove("X-Drop");

    filter.filter(requestContextReturning(restContext), responseContext);

    assertInstanceOf(FilteringHttpClientResponse.class, restContext.getVertxClientResponse());
    assertEquals(200, restContext.getResponseStatus());
    assertEquals("Custom OK", restContext.getResponseReasonPhrase());
    assertEquals(200, responseContext.getStatus());
    assertEquals("Custom OK", responseContext.getStatusInfo().getReasonPhrase());
    assertEquals("mutated", restContext.getResponseHeaders().getFirst("x-keep"));
    assertEquals(List.of("v1", "v2"), restContext.getResponseHeaders().get("X-Added"));
    assertNull(restContext.getResponseHeaders().getFirst("X-Drop"));
    assertEquals(
        "text/event-stream; charset=utf-8",
        restContext.getResponseHeaders().getFirst("Content-Type"));
  }

  @Test
  void ignoresNonOkResponse() throws Exception {
    var restContext = mock(RestClientRequestContext.class);
    when(restContext.getInvokedMethod()).thenReturn(openAiStreamingRawMethod());
    when(restContext.getVertxClientResponse()).thenReturn(mock(HttpClientResponse.class));

    filter.filter(
        requestContextReturning(restContext),
        responseContext(500, MediaType.SERVER_SENT_EVENTS_TYPE));

    verify(restContext, never()).initialiseResponse(any());
  }

  @Test
  void ignoresNonSseAndNullMediaTypes() throws Exception {
    var restContext = mock(RestClientRequestContext.class);
    when(restContext.getInvokedMethod()).thenReturn(openAiStreamingRawMethod());
    when(restContext.getVertxClientResponse()).thenReturn(mock(HttpClientResponse.class));

    filter.filter(
        requestContextReturning(restContext),
        responseContext(200, MediaType.APPLICATION_JSON_TYPE));
    filter.filter(requestContextReturning(restContext), responseContext(200, null));

    verify(restContext, never()).initialiseResponse(any());
  }

  @Test
  void ignoresWhenRestContextOrMethodOrRawResponseIsMissingOrForeign() throws Exception {
    // No unwrapped RestClientRequestContext
    var noRest = requestContextReturning(null);
    filter.filter(noRest, responseContext(200, MediaType.SERVER_SENT_EVENTS_TYPE));
    verify(noRest).unwrap(RestClientRequestContext.class);

    // Null invoked method
    var nullMethodCtx = mock(RestClientRequestContext.class);
    when(nullMethodCtx.getInvokedMethod()).thenReturn(null);
    filter.filter(
        requestContextReturning(nullMethodCtx),
        responseContext(200, MediaType.SERVER_SENT_EVENTS_TYPE));
    verify(nullMethodCtx, never()).initialiseResponse(any());

    // Foreign client method (not declared on OpenAiRestApi)
    var foreignCtx = mock(RestClientRequestContext.class);
    when(foreignCtx.getInvokedMethod()).thenReturn(String.class.getMethod("length"));
    filter.filter(
        requestContextReturning(foreignCtx),
        responseContext(200, MediaType.SERVER_SENT_EVENTS_TYPE));
    verify(foreignCtx, never()).initialiseResponse(any());

    // Null raw Vert.x response
    var nullRawCtx = mock(RestClientRequestContext.class);
    when(nullRawCtx.getInvokedMethod()).thenReturn(openAiStreamingRawMethod());
    when(nullRawCtx.getVertxClientResponse()).thenReturn(null);
    filter.filter(
        requestContextReturning(nullRawCtx),
        responseContext(200, MediaType.SERVER_SENT_EVENTS_TYPE));
    verify(nullRawCtx, never()).initialiseResponse(any());

    // Already wrapped response is not wrapped twice
    var wrappedCtx = mock(RestClientRequestContext.class);
    when(wrappedCtx.getInvokedMethod()).thenReturn(openAiStreamingRawMethod());
    when(wrappedCtx.getVertxClientResponse())
        .thenReturn(new FilteringHttpClientResponse(mock(HttpClientResponse.class)));
    filter.filter(
        requestContextReturning(wrappedCtx),
        responseContext(200, MediaType.SERVER_SENT_EVENTS_TYPE));
    verify(wrappedCtx, never()).initialiseResponse(any());
  }

  @Test
  void sseFilterDropsCommentsBareDataWhitespaceDataAndBlankLinesFirstMiddleAndLast() {
    var input =
        ": OPENROUTER PROCESSING\n\n"
            + "data:\n\n"
            + "data:   \t\n\n"
            + "data\n\n"
            + "\n\n"
            + "event: ping\n"
            + "data:\n\n"
            + "database: ignored\n\n"
            + "data: {\"id\":\"1\"}\n\n"
            + ": ping\n"
            + "data: {\"id\":\"2\"}\n\n"
            + ": keep-alive\n\n"
            + "data:\n"
            + "data:   \n\n"
            + "data: [DONE]\n\n"
            + ": trailing\n\n";

    var expected = "data: {\"id\":\"1\"}\n\ndata: {\"id\":\"2\"}\n\ndata: [DONE]\n\n";
    assertEquals(expected, filterWhole(input));
  }

  @Test
  void sseFilterPreservesMetadataMultiLineDataBrokenJsonAndCompactData() {
    var input =
        "event: message\n"
            + "id: 7\n"
            + "data:\n"
            + "data: {\"id\":\"1\"}\n"
            + "data: second\n\n"
            + "data:{\"id\":\"2\"}\n\n"
            + "data: {broken\n\n";

    assertEquals(input, filterWhole(input));
  }

  @Test
  void sseFilterHandlesCrlfStandaloneCrSplitChunksUtf8AndBom() {
    var streamWithBom =
        "\uFEFF: keep-alive\r\n\r\n"
            + "data: {\"text\":\"Olá 🚀\"}\r\n\r\n"
            + "data: {\"text\":\"cr\"}\r\r"
            + "data: {\"text\":\"next\"}\r"
            + "id: 9\r\r";

    var expected =
        "data: {\"text\":\"Olá 🚀\"}\n\n"
            + "data: {\"text\":\"cr\"}\n\n"
            + "data: {\"text\":\"next\"}\nid: 9\n\n";

    // Feed 1 byte at a time to split BOM, CRLF pairs, standalone CR, and 4-byte UTF-8 emoji.
    assertEquals(expected, filterInChunks(streamWithBom, 1));
    assertEquals(expected, filterInChunks(streamWithBom, 3));
  }

  @Test
  void sseFilterHandlesBomOnlyFirstLineShortFirstLineAndNonBomFirstLine() {
    assertEquals("data: ok\n\n", filterWhole("\uFEFF\ndata: ok\n\n"));
    assertEquals("data: ok\n\n", filterWhole("\n\ndata: ok\n\n"));
    assertEquals("data: ok\n\n", filterWhole("x\n\ndata: ok\n\n"));
    assertEquals("data: ok\n\n", filterWhole("ab\n\ndata: ok\n\n"));
    assertEquals("data: ok\n\n", filterWhole("abc\n\ndata: ok\n\n"));
  }

  @Test
  void filteringResponseSkipsKeepAliveBuffersForwardsRealOnesAndHandlesNullHandler() {
    var delegate = mock(HttpClientResponse.class);
    var installed = new AtomicReference<Handler<Buffer>>();
    when(delegate.handler(any()))
        .thenAnswer(
            invocation -> {
              installed.set(invocation.getArgument(0));
              return delegate;
            });

    var wrapped = new FilteringHttpClientResponse(delegate);
    var received = new ArrayList<String>();
    assertSame(wrapped, wrapped.handler(buf -> received.add(buf.toString(StandardCharsets.UTF_8))));

    // Keep-alive chunk produces nothing; downstream handler is not called and demand is refilled.
    installed.get().handle(Buffer.buffer(": ping\n\ndata:\n\n"));
    assertEquals(List.of(), received);
    verify(delegate, times(1)).fetch(1L);

    // Partial frame produces nothing yet; demand is refilled until the block completes.
    installed.get().handle(Buffer.buffer("data: {\"id\":"));
    assertEquals(List.of(), received);
    verify(delegate, times(2)).fetch(1L);

    // Completing the block forwards downstream without refilling demand.
    installed.get().handle(Buffer.buffer("\"1\"}\n\n"));
    assertEquals(List.of("data: {\"id\":\"1\"}\n\n"), received);
    verify(delegate, times(2)).fetch(1L);

    // Full real frame is forwarded cleanly without refilling demand.
    installed.get().handle(Buffer.buffer("data: {\"id\":\"2\"}\n\n"));
    assertEquals(List.of("data: {\"id\":\"1\"}\n\n", "data: {\"id\":\"2\"}\n\n"), received);
    verify(delegate, times(2)).fetch(1L);

    // Null handler clears the delegate's handler without throwing or requesting more demand.
    when(delegate.handler(null)).thenReturn(delegate);
    assertSame(wrapped, wrapped.handler(null));
    verify(delegate).handler(null);
    verify(delegate, times(2)).fetch(1L);
  }

  @Test
  void filteringResponseDelegatesAllHttpClientResponseMethods() {
    var delegate = mock(HttpClientResponse.class);
    var other = mock(HttpClientResponse.class);
    var headers = MultiMap.caseInsensitiveMultiMap();
    var trailers = MultiMap.caseInsensitiveMultiMap();
    var cookies = List.of("a=1");
    var socket = mock(NetSocket.class);
    var request = mock(HttpClientRequest.class);
    var bodyFuture = Future.succeededFuture(Buffer.buffer("ok"));
    var endFuture = Future.<Void>succeededFuture();

    when(delegate.fetch(5L)).thenReturn(delegate);
    when(delegate.resume()).thenReturn(delegate);
    when(delegate.pause()).thenReturn(delegate);
    when(delegate.exceptionHandler(any())).thenReturn(delegate);
    when(delegate.endHandler(any())).thenReturn(delegate);
    when(delegate.customFrameHandler(any())).thenReturn(delegate);
    when(delegate.streamPriorityHandler(any())).thenReturn(other);
    when(delegate.version()).thenReturn(HttpVersion.HTTP_1_1);
    when(delegate.statusCode()).thenReturn(200);
    when(delegate.statusMessage()).thenReturn("OK");
    when(delegate.headers()).thenReturn(headers);
    when(delegate.getHeader("content-type")).thenReturn("text/event-stream");
    when(delegate.getHeader((CharSequence) "x-test")).thenReturn("val");
    when(delegate.cookies()).thenReturn(cookies);
    when(delegate.netSocket()).thenReturn(socket);
    when(delegate.getTrailer("x-trailer")).thenReturn("t");
    when(delegate.trailers()).thenReturn(trailers);
    when(delegate.body()).thenReturn(bodyFuture);
    when(delegate.end()).thenReturn(endFuture);
    when(delegate.request()).thenReturn(request);

    var wrapped = new FilteringHttpClientResponse(delegate);
    Handler<Throwable> errHandler = t -> {};
    Handler<Void> endHandler = v -> {};
    Handler<HttpFrame> frameHandler = f -> {};
    Handler<StreamPriority> prioHandler = p -> {};

    assertSame(wrapped, wrapped.fetch(5L));
    assertSame(wrapped, wrapped.resume());
    assertSame(wrapped, wrapped.pause());
    assertSame(wrapped, wrapped.exceptionHandler(errHandler));
    assertSame(wrapped, wrapped.endHandler(endHandler));
    assertSame(wrapped, wrapped.customFrameHandler(frameHandler));
    assertSame(other, wrapped.streamPriorityHandler(prioHandler));
    assertEquals(HttpVersion.HTTP_1_1, wrapped.version());
    assertEquals(200, wrapped.statusCode());
    assertEquals("OK", wrapped.statusMessage());
    assertSame(headers, wrapped.headers());
    assertEquals("text/event-stream", wrapped.getHeader("content-type"));
    assertEquals("val", wrapped.getHeader((CharSequence) "x-test"));
    assertSame(cookies, wrapped.cookies());
    assertSame(socket, wrapped.netSocket());
    assertEquals("t", wrapped.getTrailer("x-trailer"));
    assertSame(trailers, wrapped.trailers());
    assertSame(bodyFuture, wrapped.body());
    assertSame(endFuture, wrapped.end());
    assertSame(request, wrapped.request());

    verify(delegate).fetch(5L);
    verify(delegate).resume();
    verify(delegate).pause();
    verify(delegate).exceptionHandler(errHandler);
    verify(delegate).endHandler(endHandler);
    verify(delegate).customFrameHandler(frameHandler);
    verify(delegate).streamPriorityHandler(prioHandler);
  }

  private static String filterWhole(String input) {
    var sseFilter = new SseFrameFilter();
    return new String(
        sseFilter.filter(input.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
  }

  private static String filterInChunks(String input, int chunkSize) {
    var sseFilter = new SseFrameFilter();
    var bytes = input.getBytes(StandardCharsets.UTF_8);
    var out = new ByteArrayOutputStream();
    for (int i = 0; i < bytes.length; i += chunkSize) {
      int len = Math.min(chunkSize, bytes.length - i);
      var slice = new byte[len];
      System.arraycopy(bytes, i, slice, 0, len);
      out.writeBytes(sseFilter.filter(slice));
    }
    return out.toString(StandardCharsets.UTF_8);
  }

  private static ResteasyReactiveClientRequestContext requestContextReturning(
      RestClientRequestContext restContext) {
    var req = mock(ResteasyReactiveClientRequestContext.class);
    when(req.unwrap(RestClientRequestContext.class)).thenReturn(restContext);
    return req;
  }

  private static ClientResponseContext responseContext(int status, MediaType mediaType) {
    var resp = mock(ClientResponseContext.class);
    when(resp.getStatus()).thenReturn(status);
    when(resp.getMediaType()).thenReturn(mediaType);
    return resp;
  }

  private static Method openAiStreamingRawMethod() throws NoSuchMethodException {
    return OpenAiRestApi.class.getMethod(
        "streamingChatCompletionRaw", ChatCompletionRequest.class, OpenAiRestApi.ApiMetadata.class);
  }
}
