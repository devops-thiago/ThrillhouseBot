'use client';

import Link from 'next/link';
import { useMemo } from 'react';
import { api, SessionSummary } from '@/lib/api';
import { useWebSocket, SessionEvent } from '@/hooks/useWebSocket';
import { useDashboardFetch } from '@/hooks/useDashboardFetch';
import { useInstallationFilter } from '@/hooks/useInstallationFilter';
import { InstallationFilter } from '@/components/InstallationFilter';
import {
  buildLiveReviews,
  liveReviewProgressMessage,
  liveReviewStatusLabel,
  type LiveReviewState,
} from '@/lib/live-reviews';

export default function OverviewPage() {
  const { events, connected } = useWebSocket();
  const { installations, installation, setInstallation } = useInstallationFilter();

  const lifecycleCount = useMemo(
    () =>
      events.filter(
        (e) =>
          e.type === 'review.started' ||
          e.type === 'review.completed' ||
          e.type === 'review.failed' ||
          e.type === 'review.superseded' ||
          e.type === 'review.skipped',
      ).length,
    [events],
  );

  // Refetches on mount and whenever a review lifecycle event arrives.
  const {
    data: summary,
    error: summaryError,
    retry: retrySummary,
  } = useDashboardFetch<SessionSummary>(
    () => api().summary(installation),
    [lifecycleCount, installation],
    { keepStaleWhileLoading: true },
  );

  const liveReviews = useMemo(() => buildLiveReviews(events), [events]);

  const liveEvents = events
    .filter(
      (e) =>
        e.type === 'review.started' ||
        e.type === 'review.completed' ||
        e.type === 'review.failed' ||
        e.type === 'review.superseded' ||
        e.type === 'review.skipped',
    )
    .slice(0, 10);

  return (
    <div>
      <div style={styles.heading}>
        <h1>Dashboard Overview</h1>
        <InstallationFilter
          installations={installations}
          value={installation}
          onChange={setInstallation}
        />
      </div>

      {summaryError && !summary ? (
        <div style={styles.errorBox}>
          <span style={{ color: 'var(--red)' }}>
            Could not load summary metrics: {summaryError}
          </span>
          <button type="button" onClick={retrySummary} style={styles.retryBtn}>
            Retry
          </button>
        </div>
      ) : (
        <>
          {summaryError && (
            <div style={styles.staleBanner}>
              <span style={{ color: 'var(--yellow)' }}>
                Could not refresh summary metrics: {summaryError}
              </span>
              <button type="button" onClick={retrySummary} style={styles.retryBtn}>
                Retry
              </button>
            </div>
          )}
          <div style={styles.grid}>
            <Card
              label="Total Reviews (30d)"
              value={summary?.totalReviews ?? '—'}
              subtitle={nonFailedSubtitle(summary)}
            />
            <Card
              label="Completed"
              value={summary?.completedReviews ?? '—'}
              color="var(--green)"
              subtitle={degradedSubtitle(summary)}
            />
            <Card label="Failed" value={summary?.failedReviews ?? '—'} color="var(--red)" />
            <Card label="Total Cost" value={summary ? `$${summary.totalCost.toFixed(4)}` : '—'} color="var(--yellow)" />
            <Card label="Top Model" value={summary?.topModel ?? '—'} />
          </div>
        </>
      )}

      <h2 style={{ marginTop: '2rem', marginBottom: '1rem' }}>
        Live Model Output {connected ? '🟢' : '🔴'}
      </h2>
      {liveReviews.length === 0 && (
        <p style={{ color: 'var(--text-muted)' }}>
          No active reviews. Open a PR to watch the model stream its JSON response here.
        </p>
      )}
      <div style={styles.feed}>
        {liveReviews.map((review) => (
          <LiveReviewCard key={review.sessionId} review={review} />
        ))}
      </div>

      <h2 style={{ marginTop: '2rem', marginBottom: '1rem' }}>Recent Activity</h2>
      {liveEvents.length === 0 && (
        <p style={{ color: 'var(--text-muted)' }}>No recent reviews. Push to a PR to see activity.</p>
      )}
      <div style={styles.feed}>
        {liveEvents.map((e) => (
          <EventCard key={`${e.sessionId}-${e.type}-${e.timestamp}`} event={e} />
        ))}
      </div>
    </div>
  );
}

function nonFailedSubtitle(summary: SessionSummary | null): string | undefined {
  if (!summary) {
    return undefined;
  }
  const parts: string[] = [];
  if ((summary.supersededReviews ?? 0) > 0) {
    parts.push(`${summary.supersededReviews} superseded`);
  }
  if ((summary.skippedReviews ?? 0) > 0) {
    parts.push(`${summary.skippedReviews} skipped`);
  }
  return parts.length > 0 ? parts.join(' · ') : undefined;
}

function degradedSubtitle(summary: SessionSummary | null): string | undefined {
  const degraded = summary?.degradedReviews ?? 0;
  return degraded > 0 ? `${degraded} degraded` : undefined;
}

function Card({
  label,
  value,
  color,
  subtitle,
}: {
  label: string;
  value: string | number;
  color?: string;
  subtitle?: string;
}) {
  return (
    <div style={styles.card}>
      <div style={styles.cardLabel}>{label}</div>
      <div style={{ ...styles.cardValue, color }}>{value}</div>
      {subtitle && <div style={styles.cardSub}>{subtitle}</div>}
    </div>
  );
}

function LiveReviewCard({ review }: { review: LiveReviewState }) {
  const statusLabel = liveReviewStatusLabel(review);

  return (
    <div style={styles.liveCard}>
      <div style={styles.liveHeader}>
        <span style={{ fontWeight: 600 }}>
          {review.repository}#{review.prNumber}
        </span>
        <span style={{ color: 'var(--accent)', fontSize: '0.85rem' }}>{statusLabel}</span>
      </div>
      <Link href={`/activity?id=${review.sessionId}`} style={{ fontSize: '0.85rem' }}>
        Steps, reasoning and cost so far
      </Link>
      <span style={{ color: 'var(--text-muted)', fontSize: '0.85rem' }}>{review.prTitle}</span>
      {review.reason && (
        <span style={{ color: 'var(--red)', fontSize: '0.8rem' }}>{review.reason}</span>
      )}
      {review.tail ? (
        <pre style={styles.streamBox}>
          {review.tail}
          {review.status === 'streaming' ? '\n▍' : ''}
        </pre>
      ) : (
        <p style={{ color: 'var(--text-muted)', fontSize: '0.85rem', margin: 0 }}>
          {liveReviewProgressMessage(review)}
        </p>
      )}
      {review.totalChars > 0 && (
        <span style={{ fontSize: '0.75rem', color: 'var(--text-muted)' }}>
          {review.totalChars.toLocaleString()} characters received
        </span>
      )}
    </div>
  );
}

function EventCard({ event }: { event: SessionEvent }) {
  const isCompleted = event.type === 'review.completed';
  const isDegraded = isCompleted && event.data?.status === 'completed_degraded';
  const isStarted = event.type === 'review.started';
  const isSuperseded = event.type === 'review.superseded';
  const isSkipped = event.type === 'review.skipped';
  const degradedReasons = Array.isArray(event.data?.degradedReasons)
    ? event.data.degradedReasons.map(String)
    : [];
  const icon = isDegraded
    ? '⚠️'
    : isCompleted
      ? '✅'
      : isStarted
        ? '🔄'
        : isSuperseded
          ? '⏭️'
          : isSkipped
            ? '⊘'
            : '❌';
  const titleColor = isDegraded
    ? 'var(--yellow)'
    : isCompleted
      ? 'var(--green)'
      : isStarted
        ? 'var(--accent)'
        : isSuperseded || isSkipped
          ? 'var(--text-muted)'
          : 'var(--red)';
  return (
    <div style={styles.eventCard}>
      <span style={{ color: titleColor, fontWeight: 600 }}>
        {icon} {event.repository}#{event.prNumber}
      </span>
      <span style={{ color: 'var(--text-muted)', fontSize: '0.85rem' }}>{event.prTitle}</span>
      {isStarted && (
        <span style={{ fontSize: '0.8rem', color: 'var(--text-muted)' }}>Review in progress…</span>
      )}
      {isCompleted && event.data && (
        <span style={{ fontSize: '0.8rem', color: 'var(--text-muted)' }}>
          {event.data.critical ?? 0}C / {event.data.high ?? 0}H / {event.data.medium ?? 0}M /{' '}
          {event.data.low ?? 0}L — {event.data.totalTokens ?? 0} tokens, $
          {Number(event.data.cost ?? 0).toFixed(5)}
          {isDegraded && degradedReasons.length > 0
            ? ` — degraded: ${degradedReasons.join(', ')}`
            : ''}
        </span>
      )}
      {(isSuperseded || isSkipped) && (
        <span style={{ fontSize: '0.8rem', color: 'var(--text-muted)' }}>
          {String(event.data?.reason ?? (isSuperseded ? 'Superseded' : 'Skipped'))}
        </span>
      )}
      {!isCompleted && !isStarted && !isSuperseded && !isSkipped && (
        <span style={{ fontSize: '0.8rem', color: 'var(--red)' }}>
          {event.data?.failureCategory ? `[${String(event.data.failureCategory)}] ` : ''}
          {event.data?.errorType ?? 'Error'}
        </span>
      )}
    </div>
  );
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
  grid: {
    display: 'grid',
    gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))',
    gap: '1rem',
  },
  card: {
    background: 'var(--bg-secondary)',
    border: '1px solid var(--border)',
    borderRadius: 8,
    padding: '1.25rem',
  },
  errorBox: {
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: '1rem',
    flexWrap: 'wrap',
    padding: '1.25rem',
    background: 'var(--bg-secondary)',
    border: '1px solid var(--border)',
    borderRadius: 8,
  },
  staleBanner: {
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: '1rem',
    flexWrap: 'wrap',
    padding: '0.75rem 1rem',
    marginBottom: '1rem',
    background: 'var(--bg-secondary)',
    border: '1px solid var(--yellow)',
    borderRadius: 8,
  },
  retryBtn: {
    padding: '0.5rem 1rem',
    background: 'var(--accent-emphasis)',
    color: '#fff',
    border: 'none',
    borderRadius: 6,
    cursor: 'pointer',
  },
  cardLabel: {
    fontSize: '0.8rem',
    color: 'var(--text-muted)',
    marginBottom: '0.5rem',
    textTransform: 'uppercase',
  },
  cardValue: { fontSize: '1.5rem', fontWeight: 700 },
  cardSub: { fontSize: '0.78rem', color: 'var(--text-muted)', marginTop: '0.35rem' },
  feed: { display: 'flex', flexDirection: 'column', gap: '0.5rem' },
  eventCard: {
    display: 'flex',
    flexDirection: 'column',
    gap: '0.25rem',
    padding: '0.75rem 1rem',
    background: 'var(--bg-secondary)',
    border: '1px solid var(--border)',
    borderRadius: 6,
  },
  liveCard: {
    display: 'flex',
    flexDirection: 'column',
    gap: '0.5rem',
    padding: '0.9rem 1rem',
    background: 'var(--bg-secondary)',
    border: '1px solid var(--border)',
    borderRadius: 8,
  },
  liveHeader: {
    display: 'flex',
    justifyContent: 'space-between',
    gap: '1rem',
    alignItems: 'center',
  },
  streamBox: {
    margin: 0,
    padding: '0.75rem',
    borderRadius: 6,
    overflow: 'auto',
    maxHeight: 240,
    background: 'rgba(0,0,0,0.25)',
    fontSize: '0.8rem',
    whiteSpace: 'pre-wrap',
    fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace',
  },
};
