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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts the GitHub access token and the socket ticket's session id with AES-256-GCM, so the
 * dashboard tables never hold them in the clear (#23). A value is stored as {@code v1:} followed by
 * base64 of a fresh 12-byte IV and the ciphertext with its 128-bit authentication tag; the row's
 * own hash (the session or ticket hash the store keys it by) is bound in as additional
 * authenticated data, so a ciphertext copied into another row does not decrypt.
 *
 * <p>The key comes from {@code DASHBOARD_SESSION_KEY} and is decoded eagerly, so a malformed value
 * cannot break bean creation before {@code StartupConfigValidator} has named it. A decrypt failure
 * (wrong or rotated key, tampering, a foreign format) answers empty for a value it cannot
 * authenticate; it throws only when the JDK cannot provide AES-GCM. Neither the key nor a plaintext
 * is ever logged.
 */
@ApplicationScoped
public class SessionCipher {

  public static final int KEY_LENGTH = 32;

  /** Marks the storage format; a value without it is refused rather than decoded. */
  private static final String PREFIX = "v1:";

  private static final int IV_LENGTH = 12;
  private static final int TAG_BITS = 128;

  // A holder class with a static SecureRandom must be listed under
  // --initialize-at-run-time (see quarkus.native.additional-build-args).
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  /** Empty when there is no usable key: blank, non-base64, or not 32 bytes decoded. */
  private final Optional<SecretKeySpec> key;

  @Inject
  public SessionCipher(ThrillhouseConfig config) {
    this(config.dashboard().sessionKey());
  }

  SessionCipher(Optional<String> configured) {
    this.key = configured.flatMap(SessionCipher::decode);
  }

  private SessionCipher(SecretKeySpec key) {
    this.key = Optional.of(key);
  }

  /**
   * A cipher over an explicit key, for tests. The length is checked before construction, so a
   * holder can never exist half-built.
   */
  static SessionCipher forKey(byte[] raw) {
    if (raw.length != KEY_LENGTH) {
      throw new IllegalArgumentException(
          "DASHBOARD_SESSION_KEY must be exactly " + KEY_LENGTH + " bytes");
    }
    return new SessionCipher(new SecretKeySpec(raw, "AES"));
  }

  /** Whether a usable key is configured; false means no row can be encrypted or read. */
  boolean hasKey() {
    return key.isPresent();
  }

  /**
   * Encrypts {@code plaintext} with {@code aad} bound in. Answers {@code v1:} + base64(iv ∥
   * ciphertext+tag).
   */
  String encrypt(String aad, String plaintext) {
    if (key.isEmpty()) {
      throw new IllegalStateException(
          "DASHBOARD_SESSION_KEY is not configured; the dashboard session cannot be stored");
    }
    var iv = new byte[IV_LENGTH];
    SECURE_RANDOM.nextBytes(iv);
    var plain = plaintext.getBytes(StandardCharsets.UTF_8);
    var sealed = crypt(Cipher.ENCRYPT_MODE, iv, aad, plain, 0, plain.length).orElseThrow();
    var blob = new byte[iv.length + sealed.length];
    System.arraycopy(iv, 0, blob, 0, iv.length);
    System.arraycopy(sealed, 0, blob, iv.length, sealed.length);
    return PREFIX + Base64.getEncoder().encodeToString(blob);
  }

  /**
   * Decrypts a value this cipher produced, answering empty for anything else: a wrong or rotated
   * key, tampering, or a foreign format. Answers empty for a value it cannot authenticate; throws
   * only when the JDK cannot provide AES-GCM.
   */
  Optional<String> decrypt(String aad, String stored) {
    if (key.isEmpty() || stored == null || !stored.startsWith(PREFIX)) {
      return Optional.empty();
    }
    byte[] blob;
    try {
      blob = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    }
    if (blob.length <= IV_LENGTH) {
      return Optional.empty();
    }
    var iv = Arrays.copyOfRange(blob, 0, IV_LENGTH);
    return crypt(Cipher.DECRYPT_MODE, iv, aad, blob, IV_LENGTH, blob.length - IV_LENGTH)
        .map(b -> new String(b, StandardCharsets.UTF_8));
  }

  /** The whole AES-GCM operation. Empty for input that does not authenticate. */
  private Optional<byte[]> crypt(
      int mode, byte[] iv, String aad, byte[] input, int offset, int length) {
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(mode, key.orElseThrow(), new GCMParameterSpec(TAG_BITS, iv));
      cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
      return Optional.of(cipher.doFinal(input, offset, length));
    } catch (BadPaddingException | IllegalBlockSizeException _) {
      // AEADBadTagException is a BadPaddingException: the value does not authenticate.
      return Optional.empty();
    } catch (GeneralSecurityException e) {
      // The JDK cannot provide AES-GCM at all: an environment failure, not a foreign value.
      throw new IllegalStateException("AES-GCM is not available", e);
    }
  }

  /**
   * Decodes the configured key: surrounding whitespace is trimmed, and blank, non-base64 and
   * wrong-length values answer empty. Never throws, and zeroes the decoded array once the {@link
   * SecretKeySpec} holds its own copy.
   */
  private static Optional<SecretKeySpec> decode(String value) {
    if (value.isBlank()) {
      return Optional.empty();
    }
    byte[] decoded = null;
    try {
      decoded = Base64.getDecoder().decode(value.trim());
      if (decoded.length != KEY_LENGTH) {
        return Optional.empty();
      }
      return Optional.of(new SecretKeySpec(decoded, "AES"));
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    } finally {
      if (decoded != null) {
        Arrays.fill(decoded, (byte) 0);
      }
    }
  }
}
