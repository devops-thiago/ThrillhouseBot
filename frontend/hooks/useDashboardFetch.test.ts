import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useDashboardFetch } from './useDashboardFetch';

describe('useDashboardFetch', () => {
  afterEach(() => cleanup());

  it('loads data, clears it on dep change by default, and retries on demand', async () => {
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce('first')
      .mockRejectedValueOnce('plain string error')
      .mockResolvedValueOnce('recovered');

    const { result, rerender } = renderHook(
      ({ dep }) => useDashboardFetch(() => fetcher(dep), [dep]),
      { initialProps: { dep: 1 } },
    );

    await waitFor(() => expect(result.current.data).toBe('first'));
    expect(result.current.loading).toBe(false);

    rerender({ dep: 2 });
    await waitFor(() => expect(result.current.error).toBe('Request failed'));
    expect(result.current.data).toBeNull();

    act(() => result.current.retry());
    await waitFor(() => expect(result.current.data).toBe('recovered'));
    expect(result.current.error).toBeNull();
  });

  it('keeps stale data alongside the error when keepStaleWhileLoading is true', async () => {
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce({ count: 10 })
      .mockRejectedValueOnce(new Error('Refresh failed'));

    const { result, rerender } = renderHook(
      ({ dep }) =>
        useDashboardFetch(() => fetcher(dep), [dep], { keepStaleWhileLoading: true }),
      { initialProps: { dep: 1 } },
    );

    await waitFor(() => expect(result.current.data).toEqual({ count: 10 }));

    rerender({ dep: 2 });
    await waitFor(() => expect(result.current.error).toBe('Refresh failed'));
    expect(result.current.data).toEqual({ count: 10 });
    expect(result.current.loading).toBe(false);
  });

  it('ignores settled promises after unmount', async () => {
    let resolveLate!: (value: string) => void;
    let rejectLate!: (reason: unknown) => void;

    const first = renderHook(() =>
      useDashboardFetch(
        () =>
          new Promise<string>((resolve) => {
            resolveLate = resolve;
          }),
        [],
      ),
    );
    first.unmount();
    await act(async () => {
      resolveLate('late');
      await Promise.resolve();
    });

    const second = renderHook(() =>
      useDashboardFetch(
        () =>
          new Promise<string>((_resolve, reject) => {
            rejectLate = reject;
          }),
        [],
      ),
    );
    second.unmount();
    await act(async () => {
      rejectLate(new Error('late boom'));
      await Promise.resolve();
    });

    expect(first.result.current.data).toBeNull();
    expect(second.result.current.error).toBeNull();
  });
});
