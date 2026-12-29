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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What the interceptor changes and what it leaves alone. That it is on the path the model reads,
 * and that the model takes the chunk for nothing, is {@code KeepAliveFrameStreamTest}'s to show.
 */
class EmptyAiStreamFrameInterceptorTest {

  private static final boolean ONE_EVENT = false;
  private static final boolean WHOLE_RESPONSE = true;

  @ParameterizedTest
  @ValueSource(strings = {"", "  ", "\n"})
  void aBlankEventIsReadAsAChunkWithNothingInIt(String data) throws IOException {
    assertEquals(
        EmptyAiStreamFrameInterceptor.CHUNK_WITH_NOTHING_IN_IT, intercepted(data, ONE_EVENT));
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"id\":", "{\"error\":{}}", "[DONE]"})
  void anEventThatCarriesSomethingIsLeftAlone(String data) throws IOException {
    assertSame(data, intercepted(data, ONE_EVENT));
  }

  @Test
  void aBlankWholeResponseIsLeftAlone() throws IOException {
    assertEquals("  ", intercepted("  ", WHOLE_RESPONSE));
  }

  @Test
  void aReadOfAnyOtherTypeIsLeftAlone() throws IOException {
    var entity = new Object();

    assertSame(entity, intercepted(entity, ONE_EVENT));
    assertNull(intercepted(null, ONE_EVENT));
  }

  private static Object intercepted(Object read, boolean withHeaders) throws IOException {
    var headers = new MultivaluedHashMap<String, String>();
    if (withHeaders) {
      headers.putSingle("content-type", MediaType.APPLICATION_JSON);
    }
    var context = mock(ReaderInterceptorContext.class);
    when(context.proceed()).thenReturn(read);
    when(context.getHeaders()).thenReturn(headers);
    return new EmptyAiStreamFrameInterceptor().aroundReadFrom(context);
  }
}
