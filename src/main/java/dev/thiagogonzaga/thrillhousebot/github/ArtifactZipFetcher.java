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
package dev.thiagogonzaga.thrillhousebot.github;

import dev.thiagogonzaga.thrillhousebot.config.BoundedCall;
import io.quarkus.logging.Log;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Fetches the bytes behind the pre-signed URL GitHub redirects an artifact download to — and, for
 * the opt-in CI-failure review context (#59), the tail of a job log behind the same kind of URL.
 *
 * <p>Separate from {@link GitHubTokenReads}, which gives out the URL, on purpose. That redirect
 * points at blob storage on a different host, and the installation token must not travel there: an
 * {@code Authorization} header carried across the redirect would both leak a repository-scoped
 * credential to a third party and be rejected by the storage backend, which authenticates from the
 * URL's own signature. So this issues a plain, unauthenticated GET.
 *
 * <p>The response is attacker-influenced in size (any repository can upload a large artifact), so
 * the body is read under a hard {@link #MAX_BYTES} bound. Every failure yields an empty array — a
 * coverage report the bot could not fetch must degrade to no extra review context, never to a
 * failed review.
 *
 * <p>One {@link HttpClient} serves every download for the life of the bean (#478); what may and may
 * not be done to it is on {@link #client}.
 */
@ApplicationScoped
public class ArtifactZipFetcher {

  /** Ceiling on a downloaded artifact; a coverage report zip is orders of magnitude smaller. */
  static final int MAX_BYTES = 16 * 1024 * 1024;

  /**
   * Ceiling on a job log streamed by {@link #fetchTail}. A log is read to its end to find its tail,
   * so the bound is on bytes scanned, not kept; a failing job's log is almost always far smaller.
   */
  static final long MAX_TAIL_SCAN_BYTES = 64L * 1024 * 1024;

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  /**
   * The longest the body of one download may take once its headers have arrived. The request
   * timeout stops at the headers, so without this a blob host that stalls mid-body would hold the
   * review. Two minutes passes the largest body read here on a slow link.
   */
  private static final Duration BODY_TIMEOUT = Duration.ofMinutes(2);

  /** Every failure path: no bytes, which every caller reads as "no coverage report". */
  private static final byte[] NOTHING = new byte[0];

  /**
   * The one client every download goes through, built once for the life of this bean (#478). An
   * {@code HttpClient} is thread-safe and pools its connections, and the only per-download state —
   * the request timeout — lives on the {@link HttpRequest}, so building and closing one per call
   * bought nothing and cost a selector thread plus a fresh TLS handshake each time.
   *
   * <p>No credential may ever be attached to this client: not a default header, not an
   * authenticator, not a cookie handler. It exists to make the unauthenticated hop the class
   * comment describes, and on a long-lived shared client a default {@code Authorization} header
   * would send the installation token to every blob host the client is ever pointed at. Redirects
   * are safe to follow here for exactly that reason.
   *
   * <p>{@link ProxySelector#getDefault()} is read once, when the bean is built, rather than per
   * download. Deployments behind an egress proxy set it through the JVM's system properties at
   * startup, which is what the default selector reads, so nothing changes for the documented
   * deployment model; a selector swapped at runtime is not followed, and that is stated here rather
   * than assumed.
   */
  private final HttpClient client;

  private final Duration requestTimeout;
  private final Duration bodyTimeout;

  public ArtifactZipFetcher() {
    this(REQUEST_TIMEOUT, BODY_TIMEOUT);
  }

  ArtifactZipFetcher(Duration requestTimeout, Duration bodyTimeout) {
    this.requestTimeout = requestTimeout;
    this.bodyTimeout = bodyTimeout;
    var builder =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL);
    // The default selector is absent only in exotic setups, and Builder.proxy(null) is an error, so
    // the guard is what keeps a JVM with no selector from failing every download.
    var proxySelector = ProxySelector.getDefault();
    if (proxySelector != null) {
      builder.proxy(proxySelector);
    }
    this.client = builder.build();
  }

  /**
   * Releases the client's selector thread and pooled connections when the application stops. {@code
   * shutdownNow} rather than {@code close}: close waits for in-flight requests, and a coverage
   * download is never worth holding a shutdown open for. A download that is still running fails the
   * way every other failure does — with no bytes.
   */
  @PreDestroy
  public void shutdown() {
    client.shutdownNow();
  }

  /**
   * The artifact zip's bytes, or an empty array when {@code location} is unusable or the download
   * failed. Only {@code https} is followed: the redirect target is not something this bot chose,
   * and a downgrade to plaintext is never worth a review-context nicety.
   */
  public byte[] fetch(URI location) {
    if (location == null || !"https".equalsIgnoreCase(location.getScheme())) {
      Log.debugf("Refusing to download coverage artifact from %s", location);
      return NOTHING;
    }
    return transfer(location);
  }

  /**
   * The transfer itself, with {@link #fetch}'s scheme policy already applied — separated so the
   * bytes-on-the-wire behaviour (status handling, the size bound, redirect following, failure
   * degradation) can be exercised against a loopback server without a TLS endpoint. Production
   * reaches it only through {@link #fetch}, so only {@code https} is ever transferred.
   */
  byte[] transfer(URI location) {
    return transfer(location, ArtifactZipFetcher::readBounded);
  }

  /**
   * The last {@code tailBytes} bytes behind {@code location}, or an empty array when it is unusable
   * or the download failed — the job-log hop of the opt-in CI-failure review context (#59). A
   * failing job's log is where its error is, and the error is at the end, so only a sliding window
   * of the stream is kept; a log longer than {@link #MAX_TAIL_SCAN_BYTES} is abandoned rather than
   * read without limit. Same https-only policy and same credential-free client as {@link #fetch}.
   */
  public byte[] fetchTail(URI location, int tailBytes) {
    if (location == null || !"https".equalsIgnoreCase(location.getScheme()) || tailBytes <= 0) {
      Log.debugf("Refusing to download a job log from %s", location);
      return NOTHING;
    }
    return transferTail(location, tailBytes);
  }

  /** {@link #fetchTail} with its scheme policy applied; see {@link #transfer(URI)}. */
  byte[] transferTail(URI location, int tailBytes) {
    return transfer(location, body -> readTail(body, tailBytes));
  }

  /** How one download's body is consumed. */
  @FunctionalInterface
  private interface BodyReader {
    byte[] read(InputStream body) throws IOException;
  }

  private byte[] transfer(URI location, BodyReader reader) {
    try {
      var request = HttpRequest.newBuilder(location).timeout(requestTimeout).GET().build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
      if (response.statusCode() / 100 != 2) {
        Log.debugf("Download from %s returned HTTP %d", location.getHost(), response.statusCode());
        return NOTHING;
      }
      // Closing the body is what frees a read still waiting when the limit passes.
      try (var body = response.body()) {
        return BoundedCall.within(bodyTimeout, () -> reader.read(body));
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      Log.debug("Interrupted while downloading from blob storage");
      return NOTHING;
    } catch (IOException | RuntimeException | ExecutionException | TimeoutException e) {
      Log.debugf(e, "Could not download from %s", location.getHost());
      return NOTHING;
    }
  }

  /**
   * The last {@code tailBytes} bytes of {@code in}, or nothing when the stream runs past {@link
   * #MAX_TAIL_SCAN_BYTES}. The window is twice the tail so a full buffer is compacted once per tail
   * length rather than on every read.
   */
  static byte[] readTail(InputStream in, int tailBytes) throws IOException {
    var window = new byte[tailBytes * 2];
    var buffer = new byte[8192];
    var length = 0;
    long total = 0;
    int read;
    while ((read = in.read(buffer)) != -1) {
      total += read;
      if (total > MAX_TAIL_SCAN_BYTES) {
        Log.debugf("Job log exceeds %d bytes; ignoring it", MAX_TAIL_SCAN_BYTES);
        return NOTHING;
      }
      var offset = 0;
      while (offset < read) {
        if (length == window.length) {
          System.arraycopy(window, length - tailBytes, window, 0, tailBytes);
          length = tailBytes;
        }
        var chunk = Math.min(read - offset, window.length - length);
        System.arraycopy(buffer, offset, window, length, chunk);
        length += chunk;
        offset += chunk;
      }
    }
    return Arrays.copyOfRange(window, Math.max(0, length - tailBytes), length);
  }

  /**
   * At most {@link #MAX_BYTES} of {@code in}, or nothing when the stream is longer than that. An
   * over-long body is rejected rather than truncated: half a zip is not a coverage report, and
   * silently parsing a prefix would be worse than contributing nothing.
   */
  static byte[] readBounded(InputStream in) throws IOException {
    // One byte past the cap distinguishes "exactly at the cap" from "longer than the cap".
    var bytes = in.readNBytes(MAX_BYTES + 1);
    if (bytes.length > MAX_BYTES) {
      Log.debugf("Coverage artifact exceeds %d bytes; ignoring it", MAX_BYTES);
      return NOTHING;
    }
    return bytes;
  }
}
