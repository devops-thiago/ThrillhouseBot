-- Dashboard OAuth login sessions and their WebSocket tickets (#23), so a restart keeps logins and
-- requests and sockets can land on any replica sharing the database. Rows are keyed by the SHA-256
-- of the opaque id, so a dump alone cannot be replayed as a cookie; a pending WebSocket ticket
-- holds the session id inside it, encrypted. The GitHub access token (with the session id inside
-- a ticket) is AES-256-GCM encrypted with DASHBOARD_SESSION_KEY. Rows are purged once they expire.

CREATE TABLE dashboard_session (
    sessionhash character varying(64) NOT NULL,
    login character varying(255) NOT NULL,
    accesstoken character varying(512) NOT NULL,
    avatarurl character varying(512),
    displayname character varying(255),
    createdat timestamp(6) with time zone NOT NULL,
    expiresat timestamp(6) with time zone NOT NULL,
    CONSTRAINT dashboard_session_pkey PRIMARY KEY (sessionhash)
);
CREATE INDEX idx_dashboardsession_expires ON dashboard_session (expiresat);

CREATE TABLE dashboard_socket_ticket (
    tickethash character varying(64) NOT NULL,
    sessionid character varying(255) NOT NULL,
    expiresat timestamp(6) with time zone NOT NULL,
    CONSTRAINT dashboard_socket_ticket_pkey PRIMARY KEY (tickethash)
);
CREATE INDEX idx_dashboardsocketticket_expires ON dashboard_socket_ticket (expiresat);
