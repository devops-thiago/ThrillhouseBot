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

import static org.junit.jupiter.api.Assertions.*;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The AES-256-GCM cipher the dashboard session store keeps its tokens and session ids with (#23): a
 * value round-trips under its own key and AAD, and anything else — a tampered value, another row's
 * AAD, another key, a foreign format — reads as nothing. A key that is not usable is refused before
 * a cipher exists, and a value that does not authenticate is answered as empty, never thrown.
 */
class SessionCipherTest {

  private static final String AAD =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static byte[] key() {
    var key = new byte[SessionCipher.KEY_LENGTH];
    new SecureRandom().nextBytes(key);
    return key;
  }

  /**
   * Credential-shaped test value built at run time, never a literal (AGENTS.md "Untrusted data").
   */
  private static String token() {
    return "gho_" + UUID.randomUUID();
  }

  @Test
  void aValueRoundTripsUnderItsOwnKeyAndAad() {
    var cipher = SessionCipher.forKey(key());
    var stored = token();

    var sealed = cipher.encrypt(AAD, stored);

    assertTrue(sealed.startsWith("v1:"));
    assertEquals(Optional.of(stored), cipher.decrypt(AAD, sealed));
  }

  @Test
  void aSealedValueDoesNotHoldThePlaintext() {
    var cipher = SessionCipher.forKey(key());
    var stored = token();

    var sealed = cipher.encrypt(AAD, stored);

    assertFalse(sealed.contains(stored));
    // Fresh IV per encryption: sealing the same value twice gives two different values.
    assertNotEquals(sealed, cipher.encrypt(AAD, stored));
  }

  @Test
  void aValueBoundToAnotherRowDoesNotDecrypt() {
    var cipher = SessionCipher.forKey(key());
    var sealed = cipher.encrypt(AAD, token());

    assertEquals(Optional.empty(), cipher.decrypt("another-row", sealed));
  }

  @Test
  void aTamperedValueDoesNotDecrypt() {
    var cipher = SessionCipher.forKey(key());
    var sealed = cipher.encrypt(AAD, token());
    var raw = Base64.getDecoder().decode(sealed.substring("v1:".length()));
    raw[raw.length - 1] ^= 0x01;
    var tampered = "v1:" + Base64.getEncoder().encodeToString(raw);

    assertEquals(Optional.empty(), cipher.decrypt(AAD, tampered));
  }

  @Test
  void aValueUnderAnotherKeyDoesNotDecrypt() {
    var sealed = SessionCipher.forKey(key()).encrypt(AAD, token());

    assertEquals(Optional.empty(), SessionCipher.forKey(key()).decrypt(AAD, sealed));
  }

  @Test
  void aForeignFormatIsRefusedRatherThanDecoded() {
    var cipher = SessionCipher.forKey(key());

    assertEquals(Optional.empty(), cipher.decrypt(AAD, token()));
    assertEquals(Optional.empty(), cipher.decrypt(AAD, null));
  }

  @Test
  void invalidBase64IsRefusedRatherThanDecoded() {
    var cipher = SessionCipher.forKey(key());

    assertEquals(Optional.empty(), cipher.decrypt(AAD, "v1:not-base64!"));
  }

  @Test
  void aBlobOfTwelveBytesOrFewerIsRefused() {
    var cipher = SessionCipher.forKey(key());

    assertEquals(
        Optional.empty(),
        cipher.decrypt(AAD, "v1:" + Base64.getEncoder().encodeToString(new byte[4])));
    assertEquals(
        Optional.empty(),
        cipher.decrypt(AAD, "v1:" + Base64.getEncoder().encodeToString(new byte[12])));
  }

  @Test
  void aKeyThatIsNotThirtyTwoBytesIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> SessionCipher.forKey(new byte[SessionCipher.KEY_LENGTH - 1]));
    assertThrows(
        IllegalArgumentException.class,
        () -> SessionCipher.forKey(new byte[SessionCipher.KEY_LENGTH + 1]));
  }

  @Test
  void aCipherWithoutAUsableKeyDecryptsNothingAndStoresNothing() {
    var cipher = new SessionCipher(Optional.empty());
    assertFalse(cipher.hasKey());
    assertEquals(
        Optional.empty(),
        cipher.decrypt(AAD, "v1:" + Base64.getEncoder().encodeToString(new byte[64])));
    var token = token();
    assertThrows(IllegalStateException.class, () -> cipher.encrypt(AAD, token));
  }

  @Test
  void aConfiguredKeyThatIsNotThirtyTwoBytesOfBase64IsNotUsable() {
    var cipher = new SessionCipher(Optional.of("not-base64!!"));
    assertFalse(cipher.hasKey());
    var token = token();
    assertThrows(IllegalStateException.class, () -> cipher.encrypt(AAD, token));

    var shortKey = new SessionCipher(Optional.of(Base64.getEncoder().encodeToString(new byte[16])));
    assertFalse(shortKey.hasKey());

    var blank = new SessionCipher(Optional.of("   "));
    assertFalse(blank.hasKey());

    var none = new SessionCipher(Optional.ofNullable(null));
    assertFalse(none.hasKey());
  }

  @Test
  void aConfiguredKeyIsUsedInItsCanonicalForm() {
    var key = new byte[SessionCipher.KEY_LENGTH];
    new SecureRandom().nextBytes(key);
    var configured =
        new SessionCipher(Optional.of(Base64.getEncoder().encodeToString(key).trim() + "  "));
    assertTrue(configured.hasKey());

    var stored = token();
    var sealed = configured.encrypt(AAD, stored);
    assertEquals(Optional.of(stored), configured.decrypt(AAD, sealed));
  }
}
