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

import dev.thiagogonzaga.thrillhousebot.config.ThrillhouseConfig;
import io.quarkiverse.githubapp.GitHubClientProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.kohsuke.github.GHFileNotFoundException;
import org.kohsuke.github.GHRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves a repository's own structured settings from {@code .github/thrillhousebot.yml}, cached
 * per repository with the same TTL scheme {@link InstructionsResolver} uses for the prose
 * instructions file.
 *
 * <p>A dedicated file — rather than frontmatter in the instructions file — because the instructions
 * fallback chain deliberately reaches into files owned by other tools ({@code
 * .github/copilot-instructions.md}, {@code CLAUDE.md}, {@code AGENTS.md}), and because that file's
 * whole content is handed to the model as untrusted prose; structured settings belong somewhere
 * that neither depends on which of those files won nor perturbs the prompt.
 *
 * <p>Every failure mode degrades to {@link RepoSettings#EMPTY}: the file is absent, unreadable,
 * unparseable, or the feature is switched off — in all cases the deployment defaults apply and the
 * review proceeds.
 */
@ApplicationScoped
public class RepoSettingsResolver {

  private static final Logger log = LoggerFactory.getLogger(RepoSettingsResolver.class);

  /** Config-file names tried in order; the first that exists wins. */
  static final List<String> CONFIG_FILE_CHAIN =
      List.of(".github/thrillhousebot.yml", ".github/thrillhousebot.yaml");

  private record CachedSettings(RepoSettings settings, long expiresAt) {}

  // Package-private for tests.
  final ConcurrentHashMap<String, CachedSettings> cache = new ConcurrentHashMap<>();
  static final long CACHE_TTL_MS = 5L * 60 * 1000; // 5 minutes
  static final long NEGATIVE_CACHE_TTL_MS = 60_000; // 1 minute
  static final int CACHE_SWEEP_THRESHOLD = 1_000;

  private final boolean enabled;
  private final GitHubClientProvider clientProvider;
  private final LongSupplier clock;

  @Inject
  public RepoSettingsResolver(ThrillhouseConfig config, GitHubClientProvider clientProvider) {
    this(config, clientProvider, System::currentTimeMillis);
  }

  /** Visible for tests: allows controlling the cache clock. */
  RepoSettingsResolver(
      ThrillhouseConfig config, GitHubClientProvider clientProvider, LongSupplier clock) {
    this.enabled = config.review().repoConfigEnabled();
    this.clientProvider = clientProvider;
    this.clock = clock;
  }

  /** How many repositories' withheld-files lists are kept for a read that fails. */
  static final int MAX_KEPT_WITHHELD_LISTS = 2_000;

  /**
   * The withheld-files list read last for each repository, by cache key, in the order they were
   * read, the one read longest ago let go past {@link #MAX_KEPT_WITHHELD_LISTS}. A repository's
   * list is what keeps a file's content from the model, so a read of its config that fails goes on
   * with the list read before and not with none (#1959). Every other setting still fails soft to
   * the deployment's. Guarded by itself.
   */
  private final Map<String, List<String>> keptWithheldLists = new LinkedHashMap<>();

  private void keepWithheldList(String cacheKey, List<String> list) {
    synchronized (keptWithheldLists) {
      keptWithheldLists.remove(cacheKey);
      keptWithheldLists.put(cacheKey, list);
      if (keptWithheldLists.size() > MAX_KEPT_WITHHELD_LISTS) {
        var oldest = keptWithheldLists.keySet().iterator();
        oldest.next();
        oldest.remove();
      }
    }
  }

  private void dropWithheldList(String cacheKey) {
    synchronized (keptWithheldLists) {
      keptWithheldLists.remove(cacheKey);
    }
  }

  private List<String> keptWithheldList(String cacheKey) {
    synchronized (keptWithheldLists) {
      return keptWithheldLists.get(cacheKey);
    }
  }

  /**
   * What a caller whose read of the settings failed outright goes on with: the deployment's
   * settings with the repository's withheld-files list as it was read last, or marked as not known
   * when none was.
   */
  public RepoSettings afterFailedRead(String owner, String repo, long installationId) {
    return enabled
        ? withKeptList(RepoSettings.EMPTY, cacheKey(owner, repo, installationId))
        : RepoSettings.EMPTY;
  }

  /** {@code settings} with the withheld-files list kept under {@code cacheKey}, or none known. */
  private RepoSettings withKeptList(RepoSettings settings, String cacheKey) {
    var kept = keptWithheldList(cacheKey);
    return kept == null
        ? settings.withWithheldFiles(List.of(), true)
        : settings.withWithheldFiles(kept, false);
  }

  // Keyed by installation too (#1220): a repository of the same name under another installation
  // has its own configuration.
  private static String cacheKey(String owner, String repo, long installationId) {
    return installationId + ":" + owner + "/" + repo;
  }

  /**
   * The repository's declared settings, or {@link RepoSettings#EMPTY} when it declares none (or the
   * feature is disabled). Never throws.
   */
  public RepoSettings resolve(
      String owner, String repo, String defaultBranch, long installationId) {
    if (!enabled) {
      return RepoSettings.EMPTY;
    }
    var cacheKey = cacheKey(owner, repo, installationId);

    var cached = cache.get(cacheKey);
    if (cached != null) {
      if (clock.getAsLong() < cached.expiresAt()) {
        log.debug("Using cached repository config for {}", cacheKey);
        return cached.settings();
      }
      cache.remove(cacheKey, cached);
    }

    GHRepository repository;
    try {
      repository =
          clientProvider.getInstallationClient(installationId).getRepository(owner + "/" + repo);
    } catch (GHFileNotFoundException _) {
      log.debug("Repository {}/{} not found", owner, repo);
      return RepoSettings.EMPTY;
    } catch (RuntimeException | IOException e) {
      log.warn("Could not resolve repository {}/{}: {}", owner, repo, e.toString());
      return withKeptList(RepoSettings.EMPTY, cacheKey);
    }
    var unreadable = false;
    var notGiven = false;
    for (String path : CONFIG_FILE_CHAIN) {
      var fetched = fetchAndParse(repository, defaultBranch, path, owner, repo);
      unreadable |= fetched.unreadable();
      notGiven |= fetched.notGiven();
      if (fetched.settings() == null) {
        continue;
      }
      if (unreadable || notGiven) {
        return afterAnUnreadName(fetched.settings(), cacheKey, path, unreadable);
      }
      var settings = withItsWithheldList(fetched, cacheKey);
      cache.put(cacheKey, new CachedSettings(settings, clock.getAsLong() + CACHE_TTL_MS));
      sweepExpiredEntries();
      log.info(
          "Using repository config {} for {} ({} extra ignore pattern(s), {} extra withheld"
              + " pattern(s), {} path-scoped rule block(s))",
          path,
          cacheKey,
          settings.ignoredFiles().size(),
          settings.withheldFiles().size(),
          settings.pathInstructions().size());
      return settings;
    }

    // A failure we could not read is not an answer, so it must not be cached as one (#481). The
    // review still runs on the global list — but the next one re-asks GitHub instead of spending
    // the negative TTL certain this repository has no config.
    if (unreadable) {
      log.warn(
          "Could not read a repository config for {}; running on the global settings for this"
              + " review only, without caching the result",
          cacheKey);
      return withKeptList(RepoSettings.EMPTY, cacheKey);
    }

    // A config that is there and that GitHub gave none of says nothing of the withheld-files
    // list, so the list kept applies or is marked as not known (#1959). Only a config that is
    // really absent lists no file: an answer, which ends any list kept.
    if (notGiven) {
      var unread = withKeptList(RepoSettings.EMPTY, cacheKey);
      cache.put(cacheKey, new CachedSettings(unread, clock.getAsLong() + NEGATIVE_CACHE_TTL_MS));
      sweepExpiredEntries();
      return unread;
    }
    dropWithheldList(cacheKey);
    // Cache the negative result briefly so an unconfigured repo is not re-fetched every review.
    cache.put(
        cacheKey,
        new CachedSettings(RepoSettings.EMPTY, clock.getAsLong() + NEGATIVE_CACHE_TTL_MS));
    sweepExpiredEntries();
    log.debug("No repository config file found for {}", cacheKey);
    return RepoSettings.EMPTY;
  }

  /**
   * One candidate path's outcome. The three cases decide two different things — whether the chain
   * continues, and whether the run may be remembered:
   *
   * <ul>
   *   <li>{@link #found} — the file was read. A parse that found no usable settings still answers
   *       {@link RepoSettings#EMPTY} here, because the repository has spoken, it just said nothing
   *       usable. That ends the chain, and resolve() caches it inside the loop for the full {@link
   *       RepoSettingsResolver#CACHE_TTL_MS} exactly like a config that did parse — deliberately,
   *       so a repository whose YAML is broken is not re-fetched on every single review. The cost
   *       is that fixing a broken config takes effect on the same TTL as fixing a working one.
   *   <li>{@link #ABSENT} — GitHub said the file is not there (404). The caller moves on to the
   *       next name in the chain, and "this repository has no config" is a fact worth caching.
   *   <li>{@link #NOT_GIVEN} — the file is there and GitHub gave none of it. The caller moves on as
   *       past a missing file, without taking the repository to have said it lists no file.
   *   <li>{@link #READ_FAILED} — the request itself failed (5xx, the 403 secondary rate limit, a
   *       transport error) or the payload could not be decoded. Nothing was learned about the
   *       repository, so the caller must not write that non-answer into the cache (#481).
   * </ul>
   *
   * <p>Every case runs the review on the global list, so this only decides how many candidates are
   * tried and what is remembered — never whether a review proceeds.
   */
  private record Fetched(
      RepoSettings settings, boolean unreadable, boolean withheldFilesUnread, boolean notGiven) {

    static final Fetched ABSENT = new Fetched(null, false, false, false);
    static final Fetched READ_FAILED = new Fetched(null, true, false, false);

    /**
     * The file is there and GitHub gave none of it: one over 1 MB, or one with no content. The
     * chain goes on as past a missing file, but the file says nothing of the withheld-files list
     * (#1959): a later name's list is added to the list kept and replaces nothing, and with no
     * later name the list kept applies or is marked as not known, remembered as briefly as a
     * missing file is.
     */
    static final Fetched NOT_GIVEN = new Fetched(null, false, false, true);

    static Fetched found(RepoSettingsParser.Read read) {
      return new Fetched(read.settings(), false, read.withheldFilesUnread(), false);
    }
  }

  /**
   * The settings a later name of the chain gave after an earlier name could not be read or was not
   * given. The earlier name is the one the repository's list was kept from, so the later file's
   * list does not stand for the repository's: it is added to the list kept and replaces nothing,
   * and with no list kept the result is marked, since what the earlier name lists is not known.
   *
   * <p>A name that is there and not given, one over the size GitHub returns say, stays so until it
   * is changed, so the result is remembered as briefly as a missing config is. After a read that
   * {@code failed} nothing is remembered: the next resolve asks again (#481).
   */
  private RepoSettings afterAnUnreadName(
      RepoSettings later, String cacheKey, String path, boolean failed) {
    log.warn(
        "Using repository config {} for {}, {}: an earlier name could not be read",
        path,
        cacheKey,
        failed ? "for this review only" : "re-checked shortly");
    var kept = keptWithheldList(cacheKey);
    var list = new LinkedHashSet<String>(kept == null ? List.of() : kept);
    list.addAll(later.withheldFiles());
    var settings = later.withWithheldFiles(List.copyOf(list), kept == null);
    if (!failed) {
      cache.put(cacheKey, new CachedSettings(settings, clock.getAsLong() + NEGATIVE_CACHE_TTL_MS));
      sweepExpiredEntries();
    }
    return settings;
  }

  /**
   * The settings a file gave, with the withheld-files list settled: the one the file gives, which
   * is kept for a later read that fails, or, when the file does not say what its list is, the one
   * kept from an earlier read.
   */
  private RepoSettings withItsWithheldList(Fetched fetched, String cacheKey) {
    if (fetched.withheldFilesUnread()) {
      return withKeptList(fetched.settings(), cacheKey);
    }
    keepWithheldList(cacheKey, fetched.settings().withheldFiles());
    return fetched.settings();
  }

  /** Fetches and parses one candidate path; see {@link Fetched} for what each outcome means. */
  private Fetched fetchAndParse(
      GHRepository repository, String defaultBranch, String path, String owner, String repo) {
    try {
      var file = repository.getFileContent(path, defaultBranch);
      if (file == null) {
        return Fetched.ABSENT;
      }
      if (InstructionsResolver.hasNoInlineContent(file)) {
        log.warn("Ignoring repository config {} for {}/{}: it is over 1 MB", path, owner, repo);
        return Fetched.NOT_GIVEN;
      }
      // hub4j's getContent() already decodes the base64 payload.
      var content = file.getContent();
      if (content == null) {
        return Fetched.NOT_GIVEN;
      }
      return Fetched.found(RepoSettingsParser.read(content, path));
    } catch (GHFileNotFoundException _) {
      // hub4j signals a missing file with GHFileNotFoundException (an IOException).
      log.debug("Repository config file not found: {}", path);
      return Fetched.ABSENT;
    } catch (RuntimeException | IOException e) {
      log.warn(
          "Could not read repository config {} for {}/{}: {}", path, owner, repo, e.toString());
      return Fetched.READ_FAILED;
    }
  }

  /**
   * The evict-on-read in resolve() only replaces entries whose key is requested again; without this
   * sweep the cache keeps one entry forever per repo that is never reviewed again.
   */
  void sweepExpiredEntries() {
    if (cache.size() < CACHE_SWEEP_THRESHOLD) {
      return;
    }
    var now = clock.getAsLong();
    cache.entrySet().removeIf(entry -> now >= entry.getValue().expiresAt());
  }
}
