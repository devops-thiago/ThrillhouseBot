'use client';

import { useEffect, useState } from 'react';
import { api, ApiError, SessionDetail, SessionListItem } from '@/lib/api';
import { useInstallationFilter } from '@/hooks/useInstallationFilter';
import { InstallationFilter } from '@/components/InstallationFilter';

export default function SessionsPage() {
  const { installations, installation, setInstallation } = useInstallationFilter();
  const [sessions, setSessions] = useState<SessionListItem[]>([]);
  const [page, setPage] = useState(0);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [detail, setDetail] = useState<SessionDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailNotFound, setDetailNotFound] = useState(false);

  const selectSession = (id: number | null) => {
    setSelectedId(id);
    const url = new URL(window.location.href);
    if (id == null) {
      url.searchParams.delete('id');
    } else {
      url.searchParams.set('id', String(id));
    }
    window.history.replaceState(null, '', url);
  };

  useEffect(() => {
    const fromUrl = new URLSearchParams(window.location.search).get('id');
    if (fromUrl != null && /^\d+$/.test(fromUrl)) {
      setSelectedId(Number(fromUrl));
    }
  }, []);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError(null);
    api()
      .sessions(page, undefined, installation)
      .then((data) => {
        if (cancelled) return;
        setSessions(data.sessions);
        setTotal(data.total);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (cancelled) return;
        setError(err instanceof Error ? err.message : 'Failed to load sessions');
        setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [page, reloadKey, installation]);

  useEffect(() => {
    if (selectedId == null) {
      setDetail(null);
      return;
    }
    setDetail(null);
    setDetailNotFound(false);
    setDetailLoading(true);
    let cancelled = false;
    api()
      .session(selectedId)
      .then((data) => {
        if (cancelled) return;
        setDetail(data);
        setDetailLoading(false);
      })
      .catch((err: unknown) => {
        if (cancelled) return;
        setDetail(null);
        // The API answers 404 both for a missing session and for one in a repository this
        // login cannot read, so the page cannot (and must not) tell the two apart.
        setDetailNotFound(err instanceof ApiError && err.status === 404);
        setDetailLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [selectedId]);

  const parsedAi = parseAiResponse(detail?.aiResponseJson);

  return (
    <div>
      <div style={styles.heading}>
        <h1>Session History</h1>
        <InstallationFilter
          installations={installations}
          value={installation}
          onChange={(next) => {
            setPage(0);
            setInstallation(next);
          }}
        />
      </div>

      {loading && <p>Loading...</p>}

      {!loading && error && (
        <div style={styles.loadErrorBox}>
          <span style={{ color: 'var(--red)' }}>
            Could not load sessions: {error}
          </span>
          <button
            type="button"
            onClick={() => setReloadKey((k) => k + 1)}
            style={styles.retryBtn}
          >
            Retry
          </button>
        </div>
      )}

      {!loading && !error && (
        <>
          <div style={styles.chartCard}>
            <table style={styles.table}>
              <thead>
                <tr>
                  <th style={styles.th}>Repo</th>
                  <th style={styles.th}>PR</th>
                  <th style={styles.th}>Model</th>
                  <th style={styles.th}>Status</th>
                  <th style={styles.thRight}>Tokens</th>
                  <th style={styles.thRight}>Cost</th>
                  <th style={styles.th}>Findings</th>
                  <th style={styles.th}>Time</th>
                  <th style={styles.th}></th>
                </tr>
              </thead>
              <tbody>
                {sessions.map((s) => (
                  <tr
                    key={s.id}
                    style={{
                      background:
                        selectedId === s.id ? 'rgba(88,166,255,0.08)' : undefined,
                    }}
                  >
                    <td
                      style={{
                        ...styles.td,
                        maxWidth: 150,
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap',
                      }}
                    >
                      {s.repository}
                    </td>
                    <td style={styles.td}>
                      <a
                        href={s.pullRequestUrl}
                        target="_blank"
                        rel="noopener"
                        onClick={(e) => e.stopPropagation()}
                      >
                        #{s.prNumber}
                      </a>
                    </td>
                    <td style={styles.td}>{s.model || '—'}</td>
                    <td
                      style={{
                        ...styles.td,
                        textAlign: 'center',
                        color: statusColor(s.status),
                      }}
                      title={statusTitle(s)}
                    >
                      <span>{statusEmoji(s.status)}</span>
                      {s.failureCategory && (
                        <div style={styles.categoryChip}>
                          <code>{s.failureCategory}</code>
                        </div>
                      )}
                      {s.status === 'completed_degraded' && (
                        <div style={{ ...styles.categoryChip, color: 'var(--yellow)' }}>
                          <code>degraded</code>
                        </div>
                      )}
                    </td>
                    <td style={styles.tdRight}>{(s.inputTokens + s.outputTokens).toLocaleString()}</td>
                    <td style={{ ...styles.tdRight, color: 'var(--yellow)' }}>
                      {s.pricingMissing ? (
                        <span
                          style={{ color: 'var(--orange, #d29922)' }}
                          title={`No pricing configured for ${s.model} — cost unknown, not $0`}
                        >
                          no pricing
                        </span>
                      ) : (
                        `$${s.cost.toFixed(6)}`
                      )}
                    </td>
                    <td style={{ ...styles.td, whiteSpace: 'nowrap' }}>
                      {s.criticalFindings}C / {s.highFindings}H / {s.mediumFindings}M /{' '}
                      {s.lowFindings}L
                    </td>
                    <td style={{ ...styles.td, fontSize: '0.8rem', color: 'var(--text-muted)', whiteSpace: 'nowrap' }}>
                      {new Date(s.timestamp).toLocaleString()}
                    </td>
                    <td style={styles.td}>
                      <button
                        type="button"
                        style={styles.linkButton}
                        onClick={() => selectSession(s.id)}
                      >
                        View
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          <div style={{ display: 'flex', justifyContent: 'center', gap: '1rem', marginTop: '1rem' }}>
            <button
              onClick={() => setPage((p) => Math.max(0, p - 1))}
              disabled={page === 0}
              style={styles.button}
            >
              ← Previous
            </button>
            <span style={{ padding: '0.5rem', color: 'var(--text-muted)' }}>
              Page {page + 1} of {Math.max(1, Math.ceil(total / 20))}
            </span>
            <button
              onClick={() => setPage((p) => p + 1)}
              disabled={(page + 1) * 20 >= total}
              style={styles.button}
            >
              Next →
            </button>
          </div>
        </>
      )}

      {selectedId != null && (
        <div style={styles.overlay} onClick={() => selectSession(null)}>
          <div style={styles.panel} onClick={(e) => e.stopPropagation()}>
            <div style={styles.panelHeader}>
              <h2 style={{ margin: 0 }}>Session #{selectedId}</h2>
              <button type="button" style={styles.button} onClick={() => selectSession(null)}>
                Close
              </button>
            </div>

            {detailLoading && <p>Loading session details...</p>}

            {!detailLoading && !detail && (
              <p style={{ color: 'var(--text-muted)' }}>
                {detailNotFound
                  ? 'Session not found, or it belongs to a repository you do not have access to.'
                  : 'Could not load session details.'}
              </p>
            )}

            {!detailLoading && detail && (
              <>
                <div style={styles.metaGrid}>
                  <Meta label="Repository" value={detail.repository} />
                  <Meta
                    label="Pull request"
                    value={
                      <a
                        href={detail.pullRequestUrl}
                        target="_blank"
                        rel="noopener"
                      >
                        #{detail.prNumber} — {detail.prTitle}
                      </a>
                    }
                  />
                  <Meta label="Commit" value={detail.commitSha} />
                  <Meta label="Status" value={detail.status} />
                  {detail.failureCategory && (
                    <Meta label="Category" value={<code>{detail.failureCategory}</code>} />
                  )}
                  <Meta label="Model" value={detail.model || '—'} />
                  <Meta
                    label="Tokens"
                    value={`${detail.inputTokens.toLocaleString()} in / ${detail.outputTokens.toLocaleString()} out`}
                  />
                  <Meta
                    label="Cost"
                    value={
                      detail.pricingMissing
                        ? 'unknown — no pricing configured for this model'
                        : `$${detail.cost.toFixed(6)}`
                    }
                  />
                  <Meta label="Duration" value={`${detail.durationMs} ms`} />
                  {(detail.failedModelCalls ?? 0) > 0 && (
                    <Meta label="Failed model calls" value={detail.failedModelCalls} />
                  )}
                  <Meta
                    label="Findings"
                    value={`${detail.criticalFindings}C / ${detail.highFindings}H / ${detail.mediumFindings}M / ${detail.lowFindings}L`}
                  />
                  <Meta label="Started" value={new Date(detail.timestamp).toLocaleString()} />
                  {detail.startedBy === 'restart' && (
                    <Meta label="Started by" value="The bot, after a restart interrupted the review" />
                  )}
                </div>

                {detail.degradedReasons && detail.degradedReasons.length > 0 && (
                  <div style={styles.degradedBox}>
                    <strong>Degraded review</strong>
                    <div style={styles.degradedReasonList}>
                      {detail.degradedReasons.map((reason) => (
                        <code key={reason} style={styles.reasonPill}>
                          {reason}
                        </code>
                      ))}
                    </div>
                  </div>
                )}

                {detail.errorMessage && (
                  <div
                    style={
                      detail.status === 'superseded' || detail.status === 'skipped'
                        ? styles.statusNoteBox
                        : styles.errorBox
                    }
                  >
                    <strong>
                      {detail.status === 'superseded' || detail.status === 'skipped'
                        ? 'Outcome'
                        : 'Error'}
                    </strong>
                    <p style={{ margin: '0.5rem 0 0' }}>{detail.errorMessage}</p>
                  </div>
                )}

                <h3 style={{ marginTop: '1.5rem' }}>Model output</h3>
                {!detail.aiResponseJson && (
                  <p style={{ color: 'var(--text-muted)' }}>
                    No model output was stored for this session. Only reviews after this update
                    persist the AI response.
                  </p>
                )}

                {parsedAi?.summary && (
                  <p style={{ color: 'var(--text-muted)', marginBottom: '1rem' }}>
                    {parsedAi.summary.overall_assessment ||
                      findingTotalLabel(detail, parsedAi.findings)}
                  </p>
                )}

                {parsedAi?.findings && parsedAi.findings.length > 0 ? (
                  <div style={styles.findingsList}>
                    {parsedAi.findings.map((finding, index) => (
                      <div key={`${finding.file}-${finding.line}-${index}`} style={styles.findingCard}>
                        <div style={styles.findingHeader}>
                          <span style={{ textTransform: 'uppercase', fontWeight: 700 }}>
                            {finding.risk}
                          </span>
                          <span style={{ color: 'var(--text-muted)' }}>
                            {finding.file}:{finding.line}
                          </span>
                        </div>
                        <strong>{finding.title}</strong>
                        <p style={{ margin: '0.5rem 0' }}>{finding.description}</p>
                        {finding.suggestion_old && finding.suggestion_new && (
                          <pre style={styles.codeBlock}>
                            {`- ${finding.suggestion_old}\n+ ${finding.suggestion_new}`}
                          </pre>
                        )}
                      </div>
                    ))}
                  </div>
                ) : (
                  detail.aiResponseJson && (
                    <p style={{ color: 'var(--text-muted)' }}>
                      {resultWasNotStored(detail.aiResponseJson)
                        ? 'The result of this review could not be stored. The next review that finds nothing is held for it.'
                        : 'The model returned no findings.'}
                    </p>
                  )
                )}

                {detail.aiResponseJson && (
                  <details style={{ marginTop: '1rem' }}>
                    <summary style={{ cursor: 'pointer' }}>Raw JSON</summary>
                    <pre style={styles.codeBlock}>{formatJson(detail.aiResponseJson)}</pre>
                  </details>
                )}
              </>
            )}
          </div>
        </div>
      )}
    </div>
  );
}

function statusEmoji(status: string) {
  if (status === 'completed') return '✅';
  if (status === 'completed_degraded') return '⚠️';
  if (status === 'failed') return '❌';
  if (status === 'superseded') return '⏭️';
  if (status === 'skipped') return '⊘';
  return '⏳';
}

function statusColor(status: string) {
  if (status === 'completed') return 'var(--green)';
  if (status === 'completed_degraded') return 'var(--yellow)';
  if (status === 'failed') return 'var(--red)';
  if (status === 'superseded' || status === 'skipped') return 'var(--text-muted)';
  return 'var(--yellow)';
}

function statusTitle(s: SessionListItem) {
  if (s.failureCategory) {
    return `${s.status}: ${s.failureCategory}`;
  }
  if (s.degradedReasons && s.degradedReasons.length > 0) {
    return `${s.status}: ${s.degradedReasons.join(', ')}`;
  }
  return s.status;
}

function Meta({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div>
      <div style={styles.metaLabel}>{label}</div>
      <div>{value}</div>
    </div>
  );
}

/**
 * The session's finding total as the risk table it posted counts it: the severity counts stored
 * when the review completed, which cover every finding still open, not only this round's. A
 * session that did not complete posted no table, so its stored findings are counted instead.
 */
function findingTotalLabel(detail: SessionDetail, findings?: unknown[]) {
  const isCompleted = detail.status === 'completed' || detail.status === 'completed_degraded';
  const total =
    isCompleted
      ? detail.criticalFindings + detail.highFindings + detail.mediumFindings + detail.lowFindings
      : (findings?.length ?? 0);
  return `${total} ${total === 1 ? 'finding' : 'findings'}`;
}

// What the backend stores for a review whose result could not be written
// (FindingPipeline.RESULT_NOT_STORED): valid JSON that holds no response.
function resultWasNotStored(raw: string) {
  return raw.trim() === 'null';
}

function parseAiResponse(raw?: string | null) {
  if (!raw) return null;
  try {
    return JSON.parse(raw) as {
      findings?: Array<{
        risk: string;
        file: string;
        line: number;
        title: string;
        description: string;
        suggestion_old?: string;
        suggestion_new?: string;
      }>;
      summary?: {
        overall_assessment?: string;
      };
    };
  } catch {
    return null;
  }
}

function formatJson(raw: string) {
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw;
  }
}

const styles: Record<string, React.CSSProperties> = {
  heading: {
    display: 'flex',
    flexWrap: 'wrap',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: '0.75rem',
    marginBottom: '1.5rem',
  },
  chartCard: {
    background: 'var(--bg-secondary)',
    border: '1px solid var(--border)',
    borderRadius: 8,
    padding: '1rem',
    overflow: 'auto',
  },
  table: { width: '100%', borderCollapse: 'collapse', fontSize: '0.85rem' },
  th: {
    textAlign: 'left',
    padding: '0.55rem 0.75rem',
    borderBottom: '1px solid var(--border)',
    fontSize: '0.72rem',
    fontWeight: 600,
    color: 'var(--text-muted)',
    textTransform: 'uppercase',
    whiteSpace: 'nowrap',
  },
  thRight: {
    textAlign: 'right',
    padding: '0.55rem 0.75rem',
    borderBottom: '1px solid var(--border)',
    fontSize: '0.72rem',
    fontWeight: 600,
    color: 'var(--text-muted)',
    textTransform: 'uppercase',
    whiteSpace: 'nowrap',
  },
  td: {
    textAlign: 'left',
    padding: '0.55rem 0.75rem',
    borderBottom: '1px solid var(--border)',
    verticalAlign: 'middle',
  },
  tdRight: {
    textAlign: 'right',
    padding: '0.55rem 0.75rem',
    borderBottom: '1px solid var(--border)',
    verticalAlign: 'middle',
    whiteSpace: 'nowrap',
    fontVariantNumeric: 'tabular-nums',
  },
  button: {
    padding: '0.5rem 1rem',
    background: 'var(--bg-secondary)',
    color: 'var(--text)',
    border: '1px solid var(--border)',
    borderRadius: 6,
    cursor: 'pointer',
  },
  linkButton: {
    padding: '0.25rem 0.6rem',
    background: 'transparent',
    color: 'var(--accent)',
    border: '1px solid var(--border)',
    borderRadius: 6,
    cursor: 'pointer',
  },
  overlay: {
    position: 'fixed',
    inset: 0,
    background: 'rgba(0,0,0,0.55)',
    display: 'flex',
    justifyContent: 'flex-end',
    zIndex: 200,
  },
  panel: {
    width: 'min(720px, 100%)',
    height: '100%',
    overflow: 'auto',
    background: 'var(--bg)',
    borderLeft: '1px solid var(--border)',
    padding: '1.25rem',
  },
  panelHeader: {
    display: 'flex',
    justifyContent: 'space-between',
    alignItems: 'center',
    marginBottom: '1rem',
  },
  metaGrid: {
    display: 'grid',
    gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
    gap: '0.75rem 1rem',
  },
  metaLabel: {
    fontSize: '0.75rem',
    color: 'var(--text-muted)',
    textTransform: 'uppercase',
    marginBottom: '0.25rem',
  },
  errorBox: {
    marginTop: '1rem',
    padding: '0.75rem 1rem',
    borderRadius: 8,
    border: '1px solid var(--red)',
    background: 'rgba(248,81,73,0.08)',
  },
  statusNoteBox: {
    marginTop: '1rem',
    padding: '0.75rem 1rem',
    borderRadius: 8,
    border: '1px solid var(--border)',
    background: 'var(--bg-secondary)',
  },
  degradedBox: {
    marginTop: '1rem',
    padding: '0.75rem 1rem',
    borderRadius: 8,
    border: '1px solid var(--yellow)',
    background: 'rgba(210,153,34,0.08)',
  },
  degradedReasonList: {
    display: 'flex',
    flexWrap: 'wrap',
    gap: '0.4rem',
    marginTop: '0.5rem',
  },
  reasonPill: {
    padding: '0.15rem 0.45rem',
    borderRadius: 4,
    border: '1px solid var(--border)',
    background: 'var(--bg-secondary)',
    fontSize: '0.78rem',
  },
  categoryChip: {
    marginTop: '0.2rem',
    fontSize: '0.72rem',
    color: 'var(--text-muted)',
    whiteSpace: 'nowrap',
  },
  loadErrorBox: {
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: '1rem',
    flexWrap: 'wrap',
    padding: '1rem 1.25rem',
    borderRadius: 8,
    border: '1px solid var(--red)',
    background: 'rgba(248,81,73,0.08)',
  },
  retryBtn: {
    padding: '0.5rem 1rem',
    background: 'var(--accent-emphasis)',
    color: '#fff',
    border: 'none',
    borderRadius: 6,
    cursor: 'pointer',
  },
  findingsList: { display: 'flex', flexDirection: 'column', gap: '0.75rem' },
  findingCard: {
    padding: '0.75rem 1rem',
    borderRadius: 8,
    border: '1px solid var(--border)',
    background: 'var(--bg-secondary)',
  },
  findingHeader: {
    display: 'flex',
    justifyContent: 'space-between',
    gap: '1rem',
    marginBottom: '0.35rem',
  },
  codeBlock: {
    marginTop: '0.5rem',
    padding: '0.75rem',
    borderRadius: 6,
    overflow: 'auto',
    background: 'rgba(0,0,0,0.25)',
    fontSize: '0.8rem',
    whiteSpace: 'pre-wrap',
  },
};
