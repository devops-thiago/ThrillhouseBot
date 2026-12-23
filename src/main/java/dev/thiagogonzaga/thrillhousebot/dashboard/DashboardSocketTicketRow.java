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
 * One single-use WebSocket ticket (#1223, #23), shared by every instance on the database: a ticket
 * is fetched over REST on one replica and its socket can land on another. The key is the SHA-256 of
 * the opaque ticket; {@code sessionId} holds the session id AES-256-GCM encrypted with {@code
 * DASHBOARD_SESSION_KEY} ({@link SessionCipher}) bound to this row's hash, because only the hash is
 * stored elsewhere and redeem must hand back the raw id. Redeemed at most once ({@link
 * DashboardSocketTicketRepository#redeem}) and deleted once it expires ({@link
 * DashboardSessionPurge}).
 */
@Entity
@Table(
    name = "dashboard_socket_ticket",
    indexes = @Index(name = "idx_dashboardsocketticket_expires", columnList = "expiresAt"))
@RegisterForReflection
public class DashboardSocketTicketRow extends PanacheEntityBase {

  /** Hex SHA-256 of the ticket; the ticket itself is never stored. */
  @Id
  @Column(length = 64)
  String ticketHash;

  /** The session id the ticket was issued for, encrypted ({@link SessionCipher}). */
  @Column(nullable = false, length = 255)
  String sessionId;

  @Column(nullable = false)
  Instant expiresAt;
}
