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

import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import java.io.IOException;

/**
 * Keeps a frame that carries nothing from ending the model's stream (#552, #1935).
 *
 * <p>While a model reasons, a provider holds the connection open with a comment ({@code : ping}), a
 * bare {@code data:} or a stray blank line. RESTEasy hands each to quarkus-langchain4j as an event
 * whose data is the empty string, and its client parses the data of every event as JSON. An event
 * cannot be dropped from here, so a blank one is read as a chunk that says nothing: the id is there
 * because the client takes a chunk without one for an error, and it is blank because a blank id is
 * the one the client does not copy into the response.
 *
 * <p>Every REST client gets this interceptor, so it changes only a {@code String} read with no
 * response headers, which is how a single server-sent event is read; the model's client is the only
 * one that streams. The body of a whole response is read with its headers and is left as it is.
 *
 * <p>quarkus-langchain4j filters these frames itself from 2.1.0; remove this class with that
 * upgrade.
 */
@Provider
@ConstrainedTo(RuntimeType.CLIENT)
public class EmptyAiStreamFrameInterceptor implements ReaderInterceptor {

  static final String CHUNK_WITH_NOTHING_IN_IT = "{\"id\":\"\"}";

  @Override
  public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
    var read = context.proceed();
    var emptyFrame =
        read instanceof String data && data.isBlank() && context.getHeaders().isEmpty();
    return emptyFrame ? CHUNK_WITH_NOTHING_IN_IT : read;
  }
}
