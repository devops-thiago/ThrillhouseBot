import { describe, expect, it, vi } from 'vitest';
import { createMockApi, mockSessionEvents } from './mock-data';

describe('createMockApi', () => {
  it('returns dashboard payloads matching API shapes', async () => {
    const mock = createMockApi();

    const installations = await mock.installations();
    expect(installations.length).toBeGreaterThan(0);

    const summary = await mock.summary();
    expect(summary.totalReviews).toBeGreaterThan(0);

    const defaultCosts = await mock.costs();
    expect(defaultCosts.period).toBe('month');

    const costs = await mock.costs('week');
    expect(costs.period).toBe('week');
    expect(costs.byModel.length).toBeGreaterThan(0);

    const defaultTokens = await mock.tokens();
    expect(defaultTokens.period).toBe('month');

    const tokens = await mock.tokens('month');
    expect(tokens.totalTokens).toBeGreaterThan(0);

    const sessions = await mock.sessions();
    expect(sessions.sessions[0].repository).toContain('/');

    const filtered = await mock.sessions(0, sessions.sessions[0].repository);
    expect(filtered.sessions).toHaveLength(1);
    const unmatched = await mock.sessions(0, 'other/repo');
    expect(unmatched.sessions).toEqual([]);

    const detail = await mock.session(1);
    expect(detail.id).toBe(1);
    expect(detail.commitSha).toBeTruthy();
    await expect(mock.session(999)).rejects.toThrow('API error: 404');
  });

  it('supports simulated latency and produces mock session events', async () => {
    vi.useFakeTimers();
    try {
      const mock = createMockApi(25);
      const pending = mock.summary();
      await vi.advanceTimersByTimeAsync(25);
      expect((await pending).totalReviews).toBeGreaterThan(0);
    } finally {
      vi.useRealTimers();
    }

    const events = mockSessionEvents();
    expect(events.length).toBeGreaterThan(0);
    expect(events[0].type).toBe('review.stream');
    expect(events.at(-1)?.type).toBe('review.completed');
  });
});
