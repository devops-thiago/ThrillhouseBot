import { describe, expect, it } from 'vitest';
import type { SessionEvent } from '@/hooks/useWebSocket';
import {
  buildLiveReviews,
  liveReviewProgressMessage,
  liveReviewStatusLabel,
} from './live-reviews';

function event(
  type: SessionEvent['type'],
  sessionId: number,
  data: Record<string, unknown> = {},
  timestamp = '2026-07-07T12:00:00.000Z',
): SessionEvent {
  return {
    type,
    sessionId,
    repository: 'devops-thiago/ThrillhouseBot',
    prNumber: 99,
    prTitle: 'Large PR',
    commitSha: 'abc1234',
    timestamp,
    data,
  };
}

describe('buildLiveReviews', () => {
  it('shows batch progress instead of a frozen empty stream', () => {
    const reviews = buildLiveReviews([
      event('review.batch', 42, { batchIndex: 2, batchCount: 4 }, '2026-07-07T12:00:02.000Z'),
      event('review.started', 42, {}, '2026-07-07T12:00:01.000Z'),
    ]);

    expect(reviews).toHaveLength(1);
    expect(reviews[0].status).toBe('batching');
    expect(reviews[0].batchIndex).toBe(2);
    expect(reviews[0].batchCount).toBe(4);
    expect(liveReviewStatusLabel(reviews[0])).toBe('Reviewing batch 2/4');
    expect(liveReviewProgressMessage(reviews[0])).toContain('batch 2 of 4');
  });

  it('returns to streaming when token events arrive on a normal review', () => {
    const reviews = buildLiveReviews([
      event(
        'review.stream',
        7,
        { tail: '{"findings":[]}', totalChars: 16, attempt: 1, maxAttempts: 5 },
        '2026-07-07T12:00:03.000Z',
      ),
      event('review.started', 7, {}, '2026-07-07T12:00:01.000Z'),
    ]);

    expect(reviews[0].status).toBe('streaming');
    expect(reviews[0].totalChars).toBe(16);
  });

  it('shows no live review for a usage report that came after the review ended', () => {
    const reviews = buildLiveReviews([
      event('review.progress', 5, { inputTokens: 10, outputTokens: 2 }, '2026-07-07T12:00:06.000Z'),
      event('review.completed', 4, {}, '2026-07-07T12:00:05.000Z'),
    ]);

    expect(reviews).toEqual([]);
  });

  it('drops completed sessions from the live feed', () => {
    const reviews = buildLiveReviews([
      event('review.completed', 5, {}, '2026-07-07T12:00:05.000Z'),
      event('review.batch', 5, { batchIndex: 1, batchCount: 3 }, '2026-07-07T12:00:02.000Z'),
      event('review.started', 5, {}, '2026-07-07T12:00:01.000Z'),
    ]);

    expect(reviews).toHaveLength(0);
  });

  it('drops superseded and skipped sessions and includes failureCategory on failed reviews', () => {
    const reviews = buildLiveReviews([
      event('review.superseded', 5, { category: 'superseded' }, '2026-07-07T12:00:05.000Z'),
      event('review.skipped', 6, { category: 'budget_skipped' }, '2026-07-07T12:00:05.000Z'),
      event(
        'review.failed',
        7,
        { errorType: 'bad key', failureCategory: 'provider_key_rejected' },
        '2026-07-07T12:00:04.000Z',
      ),
      event('review.started', 5, {}, '2026-07-07T12:00:01.000Z'),
      event('review.started', 6, {}, '2026-07-07T12:00:01.000Z'),
      event('review.started', 7, {}, '2026-07-07T12:00:01.000Z'),
    ]);

    expect(reviews).toHaveLength(1);
    expect(reviews[0].sessionId).toBe(7);
    expect(reviews[0].status).toBe('failed');
    expect(reviews[0].reason).toBe('provider_key_rejected: bad key');
  });

  it('tracks retry, stream_failed and uncategorized failed transitions after review.started', () => {
    const reviews = buildLiveReviews([
      event('review.retry', 1, { attempt: 2, maxAttempts: 4, reason: 'HTTP 429' }, '2026-07-07T12:00:05.000Z'),
      event('review.stream.failed', 2, { attempt: 1, maxAttempts: 3, reason: 'socket reset' }, '2026-07-07T12:00:04.000Z'),
      event('review.failed', 3, {}, '2026-07-07T12:00:03.000Z'),
      event('review.started', 1, {}, '2026-07-07T12:00:01.000Z'),
      event('review.started', 2, {}, '2026-07-07T12:00:01.000Z'),
      event('review.started', 3, {}, '2026-07-07T12:00:01.000Z'),
    ]);

    expect(reviews.map((r) => [r.sessionId, r.status, r.reason])).toEqual([
      [1, 'retrying', 'HTTP 429'],
      [2, 'stream_failed', 'socket reset'],
      [3, 'failed', 'Review failed'],
    ]);
    expect(liveReviewStatusLabel(reviews[0])).toBe('Retrying attempt 2/4');
    expect(liveReviewStatusLabel(reviews[1])).toBe('Attempt 1/3 failed');
    expect(liveReviewStatusLabel(reviews[2])).toBe('Review failed');
    expect(liveReviewProgressMessage(reviews[0])).toBe('Waiting for model tokens…');
  });

  it('creates live reviews when mid-stream events arrive without review.started and caps at 5', () => {
    const reviews = buildLiveReviews([
      event('review.stream', 10, { tail: 'abc', totalChars: 3 }, '2026-07-07T12:00:06.000Z'),
      event('review.batch', 11, { batchIndex: 1, batchCount: 0 }, '2026-07-07T12:00:05.000Z'),
      event('review.retry', 12, { attempt: 2, reason: 'timeout' }, '2026-07-07T12:00:04.000Z'),
      event('review.stream.failed', 13, { reason: 'eof' }, '2026-07-07T12:00:03.000Z'),
      event('review.failed', 14, { failureCategory: 'timeout', errorType: '504' }, '2026-07-07T12:00:02.000Z'),
      event('review.phase', 15, { phase: 'review' }, '2026-07-07T12:00:01.000Z'),
    ]);

    expect(reviews).toHaveLength(5);
    expect(reviews.map((r) => r.sessionId)).toEqual([10, 11, 12, 13, 14]);
    expect(liveReviewStatusLabel(reviews[0])).toBe('Streaming attempt 1/5');
    expect(liveReviewStatusLabel(reviews[1])).toBe('Reviewing large PR');
    expect(liveReviewProgressMessage(reviews[1])).toContain('map-reduce reviews');
    expect(reviews[4].reason).toBe('timeout: 504');

    const fallbackOnly = buildLiveReviews([
      event('review.phase', 20, { phase: 'context' }, '2026-07-07T12:00:01.000Z'),
    ]);
    expect(fallbackOnly).toHaveLength(1);
    expect(fallbackOnly[0].status).toBe('streaming');
  });
});
