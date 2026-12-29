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
package dev.thiagogonzaga.thrillhousebot.restart;

import io.smallrye.certs.CertificateGenerator;
import io.smallrye.certs.CertificateRequest;
import io.smallrye.certs.Format;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * A certificate for {@code 127.0.0.1} made for one test run, since the packaged bot sends its
 * credentials to an HTTPS address only.
 *
 * @param keys the store the fake GitHub serves it from
 * @param trust the store that makes the bot trust it
 */
record TestCertificate(Path keys, Path trust) {

  static final String PASSWORD = "restart-test";

  static TestCertificate in(Path directory) throws Exception {
    new CertificateGenerator(directory, true)
        .generate(
            new CertificateRequest()
                .withName("github")
                .withCN("127.0.0.1")
                .withSubjectAlternativeName("IP:127.0.0.1")
                .withPassword(PASSWORD)
                .withFormat(Format.PKCS12));
    return new TestCertificate(
        directory.resolve("github-keystore.p12"), directory.resolve("github-truststore.p12"));
  }

  SSLContext serverContext() throws IOException, GeneralSecurityException {
    var store = KeyStore.getInstance("PKCS12");
    try (var in = Files.newInputStream(keys)) {
      store.load(in, PASSWORD.toCharArray());
    }
    var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    managers.init(store, PASSWORD.toCharArray());
    var context = SSLContext.getInstance("TLS");
    context.init(managers.getKeyManagers(), null, null);
    return context;
  }
}
