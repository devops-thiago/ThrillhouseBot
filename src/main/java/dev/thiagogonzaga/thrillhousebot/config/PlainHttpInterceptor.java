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

import io.smallrye.config.ConfigSourceInterceptor;
import io.smallrye.config.ConfigSourceInterceptorContext;
import io.smallrye.config.ConfigValue;
import java.io.Serial;

/**
 * Keeps the plain HTTP port closed unless {@code ALLOW_PLAIN_HTTP} is true.
 *
 * <p>Quarkus opens the plain port unless {@code quarkus.http.insecure-requests} says otherwise, and
 * a property expression cannot turn a boolean into that setting's {@code enabled} or {@code
 * disabled}. So when the Quarkus setting is not set, it is answered here from {@code
 * thrillhousebot.listener.allow-plain-http}. A value set on the Quarkus setting itself wins.
 */
public class PlainHttpInterceptor implements ConfigSourceInterceptor {

  @Serial private static final long serialVersionUID = 1L;

  @Override
  public ConfigValue getValue(ConfigSourceInterceptorContext context, String name) {
    var configured = context.proceed(name);
    if (!ListenerSettings.INSECURE_REQUESTS.equals(name) || isSet(configured)) {
      return configured;
    }
    var allowed = context.restart(ListenerSettings.ALLOW_PLAIN_HTTP);
    var derived = isSet(allowed) && Boolean.parseBoolean(allowed.getValue().strip());
    var value = derived ? "enabled" : "disabled";
    return ConfigValue.builder()
        .withName(name)
        .withValue(value)
        .withRawValue(value)
        .withConfigSourceName(PlainHttpInterceptor.class.getSimpleName())
        .build();
  }

  private static boolean isSet(ConfigValue value) {
    return value != null && value.getValue() != null && !value.getValue().isBlank();
  }
}
