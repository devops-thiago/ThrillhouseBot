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
package dev.thiagogonzaga.thrillhousebot.dashboard;

/**
 * Thrown when the dashboard session store could not be read or written (#23). REST paths map it to
 * a 503 without the cause's detail, which could carry SQL or table names ({@link
 * DashboardSessionStoreExceptionMapper}). The re-check round and the 25 s access re-check (which
 * keeps the last scope) treat a store failure as "could not check": live events keep flowing for up
 * to 30 s past the last confirmation ({@code DashboardSessionStore.LIVE_STALENESS_LIMIT}), then
 * stop until a re-check round succeeds; the events sent meanwhile are not replayed, so the page
 * must be reloaded to show them.
 */
public class DashboardSessionStoreException extends RuntimeException {

  public DashboardSessionStoreException(Throwable cause) {
    super(cause);
  }
}
