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

import static dev.thiagogonzaga.thrillhousebot.github.GitHubStub.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import dev.thiagogonzaga.thrillhousebot.TestMappers;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.CreateCommitRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.CreatePullRequestRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.CreateRefRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.CreateTreeRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.CreatedPullRequest;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.GitCommit;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.GitObject;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.TreeEntry;
import dev.thiagogonzaga.thrillhousebot.github.GitHubGitDataClient.TreeRef;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * #1499: the calls the {@code /fix} command pushes a fix with, through the real REST client against
 * a loopback GitHub: the path and JSON body of each request, what the answer is mapped to, and how
 * a refused write reaches the caller. {@code FixServiceTest} covers the orchestration with mocks of
 * this client, which cannot show a wrong path or field name.
 */
@QuarkusTest
class GitHubGitDataClientTest {

  private static final String AUTH = "Bearer token";
  private static final String ACCEPT = "application/vnd.github+json";
  private static final String ROOT = "/repos/o/r";
  private static final String BRANCH = "thrillhousebot/fix-7-99-c1c1c1c";
  private static final ObjectMapper JSON = TestMappers.strict();

  private GitHubStub stub;
  private GitHubGitDataClient client;

  @BeforeEach
  void start() {
    stub = GitHubStub.start();
    client =
        QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI.create(stub.url()))
            .build(GitHubGitDataClient.class);
  }

  @AfterEach
  void stop() {
    stub.close();
  }

  /** Fails unless the stub got exactly one request, and it is this one. */
  private void assertSent(String method, String path, String body) throws JacksonException {
    assertEquals(1, stub.received().size(), () -> "requests sent: " + stub.received());
    var sent = stub.received().getFirst();
    assertEquals(method + " " + ROOT + path, sent.method() + " " + sent.uri());
    assertEquals(AUTH, sent.authorization());
    if (body == null) {
      assertEquals("", sent.body());
    } else {
      assertEquals(JSON.readTree(body), JSON.readTree(sent.body()));
    }
  }

  @Test
  void aCommitIsReadByItsShaAndYieldsItsTree() throws Exception {
    stub.on(
        "GET " + ROOT + "/git/commits/h1",
        json(
            200,
            """
            {"sha": "h1", "message": "feat: x", "tree": {"sha": "t0", "url": "https://x/t0"},
             "parents": [{"sha": "p0"}]}
            """));

    var commit = client.getCommit(AUTH, ACCEPT, "o", "r", "h1");

    assertEquals(new GitCommit("h1", new TreeRef("t0")), commit);
    assertSent("GET", "/git/commits/h1", null);
  }

  @Test
  void aTreeIsWrittenOnItsBaseTreeWithEachFilesModeAndContent() throws Exception {
    stub.on("POST " + ROOT + "/git/trees", json(201, "{\"sha\":\"t1\",\"truncated\":false}"));

    var tree =
        client.createTree(
            AUTH,
            ACCEPT,
            "o",
            "r",
            new CreateTreeRequest(
                "t0",
                List.of(
                    TreeEntry.file("src/A.java", TreeEntry.REGULAR_FILE, "class A {}\n"),
                    TreeEntry.file("run.sh", TreeEntry.EXECUTABLE_FILE, "#!/bin/sh\n"))));

    assertEquals(new GitObject("t1"), tree);
    assertSent(
        "POST",
        "/git/trees",
        """
        {"base_tree": "t0",
         "tree": [
           {"path": "src/A.java", "mode": "100644", "type": "blob", "content": "class A {}\\n"},
           {"path": "run.sh", "mode": "100755", "type": "blob", "content": "#!/bin/sh\\n"}]}
        """);
  }

  @Test
  void aCommitIsWrittenOnItsTreeAndParent() throws Exception {
    stub.on("POST " + ROOT + "/git/commits", json(201, "{\"sha\":\"c1\",\"message\":\"fix\"}"));

    var commit =
        client.createCommit(
            AUTH, ACCEPT, "o", "r", new CreateCommitRequest("fix: a\n\nwhy", "t1", List.of("h1")));

    assertEquals(new GitObject("c1"), commit);
    assertSent(
        "POST",
        "/git/commits",
        """
        {"message": "fix: a\\n\\nwhy", "tree": "t1", "parents": ["h1"]}
        """);
  }

  @Test
  void aBranchRefIsCreatedFullyQualifiedAtTheCommit() throws Exception {
    stub.on(
        "POST " + ROOT + "/git/refs",
        json(201, "{\"ref\":\"refs/heads/" + BRANCH + "\",\"object\":{\"sha\":\"c1\"}}"));

    client.createRef(
        AUTH, ACCEPT, "o", "r", new CreateRefRequest("refs/heads/" + BRANCH, "c1c1c1c0"));

    assertSent(
        "POST", "/git/refs", "{\"ref\": \"refs/heads/" + BRANCH + "\", \"sha\": \"c1c1c1c0\"}");
  }

  @Test
  void aPullRequestIsOpenedFromTheBranchAndYieldsItsNumberAndAddress() throws Exception {
    stub.on(
        "POST " + ROOT + "/pulls",
        json(
            201,
            "{\"number\":12,\"state\":\"open\",\"html_url\":\"https://github.example/o/r/pull/12\"}"));

    var created =
        client.createPullRequest(
            AUTH,
            ACCEPT,
            "o",
            "r",
            new CreatePullRequestRequest("Fix: a", "the body", BRANCH, "feature", true));

    assertEquals(new CreatedPullRequest(12, "https://github.example/o/r/pull/12"), created);
    assertSent(
        "POST",
        "/pulls",
        "{\"title\": \"Fix: a\", \"body\": \"the body\", \"head\": \""
            + BRANCH
            + "\", \"base\": \"feature\", \"maintainer_can_modify\": true}");
  }

  /**
   * A 403 without {@code contents: write} and a 422 for a ref that exists are not throttling, so
   * the write is sent once and the status reaches {@code FixService}, which answers with the
   * push-failed reply.
   */
  @ParameterizedTest
  @CsvSource({"403, Resource not accessible by integration", "422, Reference already exists"})
  void aRefusedRefWriteIsSentOnceAndCarriesItsStatus(int status, String message) {
    stub.on("POST " + ROOT + "/git/refs", json(status, "{\"message\":\"" + message + "\"}"));
    var request = new CreateRefRequest("refs/heads/" + BRANCH, "c1c1c1c0");

    var refused =
        assertThrows(
            WebApplicationException.class, () -> client.createRef(AUTH, ACCEPT, "o", "r", request));

    assertEquals(status, refused.getResponse().getStatus());
    assertEquals(1, stub.received().size(), () -> "requests sent: " + stub.received());
  }

  @Test
  void deletesTheNamedBranchInsideTheBotsNamespace() {
    var api = mock(GitHubGitDataClient.class);
    doCallRealMethod()
        .when(api)
        .deleteBotBranch(anyString(), anyString(), anyString(), anyString(), anyString());

    api.deleteBotBranch("token t", "json", "o", "r", "fix-7-555-abcdef0");

    verify(api).deleteBotBranchOnce("token t", "json", "o", "r", "fix-7-555-abcdef0");
  }

  /** The delete call's path is fixed to the bot's namespace; only the last segment varies. */
  @Test
  void theDeleteCallsPathStaysInsideTheBotsNamespace() throws Exception {
    var method =
        GitHubGitDataClient.class.getMethod(
            "deleteBotBranchOnce",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class);

    assertEquals(
        "/repos/{owner}/{repo}/git/refs/heads/"
            + GitHubGitDataClient.BOT_BRANCH_NAMESPACE
            + "{name}",
        method.getAnnotation(Path.class).value());
  }

  // Only a name of the shape the fix branch is given is sent: anything else could address a ref
  // outside the namespace once the server reads the path.
  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        " ",
        ".",
        "..",
        "../main",
        "fix-7-555-abcdef0/x",
        "fix-7-555-abcdef0\\x",
        "fix-7-555-abc%2F00",
        "main",
        "fix-7-555-ABCDEF0",
        "fix-7-555-abcdef",
        "fix-7-555-abcdef01",
        "fix-7-555-ghijklm",
        "fix-a-555-abcdef0",
        "fix-7-555-abcdef0 "
      })
  void refusesANameThatIsNotAFixBranchsWithoutACall(String name) {
    var api = mock(GitHubGitDataClient.class);
    doCallRealMethod().when(api).deleteBotBranch(any(), any(), any(), any(), any());

    assertThrows(
        IllegalArgumentException.class,
        () -> api.deleteBotBranch("token t", "json", "o", "r", name));

    verify(api, never()).deleteBotBranchOnce(any(), any(), any(), any(), any());
  }
}
