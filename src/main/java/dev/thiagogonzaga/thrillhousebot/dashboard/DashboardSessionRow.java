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

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * One dashboard login session (#23), shared by every instance on the database, so a restart keeps
 * logins and a request that lands on another replica still sees the session. Rows are keyed by the
 * SHA-256 of the opaque session id, so a dump alone cannot be replayed as a cookie, and the GitHub
 * access token is AES-256-GCM encrypted with {@code DASHBOARD_SESSION_KEY} ({@link SessionCipher}),
 * bound to this row's hash. Not scoped by installation: the row is the login, not review data. It
 * is deleted on logout, once it expires ({@link DashboardSessionPurge}), or when GitHub rejects its
 * token.
 */
@Entity
@Table(
    name = "dashboard_session",
    indexes = @Index(name = "idx_dashboardsession_expires", columnList = "expiresAt"))
@RegisterForReflection
public class DashboardSessionRow extends PanacheEntityBase {

  /**
   * Hex SHA-256 of the session id; the id is never stored in the clear (a pending ticket row holds
   * it encrypted).
   */
  @Id
  @Column(length = 64)
  String sessionHash;

  @Column(nullable = false)
  String login;

  /**
   * The GitHub access token, {@code v1:} + base64 of IV and ciphertext ({@link SessionCipher}).
   * Never stored in the clear. 512 characters hold a plaintext of up to 353 bytes once the prefix
   * and the base64 of IV, ciphertext and tag are added.
   */
  @Column(nullable = false, length = 512)
  String accessToken;

  @Column(length = 512)
  String avatarUrl;

  @Column(length = 255)
  String displayName;

  @Column(nullable = false)
  Instant createdAt;

  /**
   * When the session ends; a read past it answers no session, and {@link DashboardSessionPurge}
   * deletes the row.
   */
  @Column(nullable = false)
  Instant expiresAt;
}
