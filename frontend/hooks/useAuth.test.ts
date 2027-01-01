import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAuth } from './useAuth';
import { mockUser } from '@/lib/mock-data';

function respond(status: number, body: unknown = {}) {
  return vi.fn().mockResolvedValue({
    status,
    ok: status >= 200 && status < 300,
    json: () => Promise.resolve(body),
  });
}

describe('useAuth', () => {
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
    vi.resetModules();
  });

  it('loads the signed-in user from /api/auth/me', async () => {
    const fetchMock = respond(200, mockUser);
    vi.stubGlobal('fetch', fetchMock);

    const { result } = renderHook(() => useAuth());
    expect(result.current.loading).toBe(true);

    await waitFor(() => expect(result.current.loading).toBe(false));

    expect(fetchMock).toHaveBeenCalledWith('/api/auth/me', { credentials: 'include' });
    expect(result.current.user).toEqual(mockUser);
    expect(result.current.isAuthenticated).toBe(true);
    expect(result.current.accessDenied).toBe(false);
    expect(result.current.unavailable).toBe(false);
  });

  it('sets accessDenied on 403 and unavailable on 503', async () => {
    vi.stubGlobal('fetch', respond(403));
    const denied = renderHook(() => useAuth());
    await waitFor(() => expect(denied.result.current.loading).toBe(false));
    expect(denied.result.current.accessDenied).toBe(true);
    expect(denied.result.current.unavailable).toBe(false);
    expect(denied.result.current.user).toBeNull();

    vi.stubGlobal('fetch', respond(503));
    const unreachable = renderHook(() => useAuth());
    await waitFor(() => expect(unreachable.result.current.loading).toBe(false));
    expect(unreachable.result.current.unavailable).toBe(true);
    expect(unreachable.result.current.accessDenied).toBe(false);
    expect(unreachable.result.current.user).toBeNull();
  });

  it('clears auth on 401 and on initial network errors', async () => {
    vi.stubGlobal('fetch', respond(401));
    const unauth = renderHook(() => useAuth());
    await waitFor(() => expect(unauth.result.current.loading).toBe(false));
    expect(unauth.result.current.user).toBeNull();
    expect(unauth.result.current.accessDenied).toBe(false);
    expect(unauth.result.current.unavailable).toBe(false);

    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));
    const offline = renderHook(() => useAuth());
    await waitFor(() => expect(offline.result.current.loading).toBe(false));
    expect(offline.result.current.user).toBeNull();
    expect(offline.result.current.accessDenied).toBe(false);
    expect(offline.result.current.unavailable).toBe(false);
  });

  it('refreshes on window focus without dropping the user on a transient network error', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve(mockUser) })
      .mockRejectedValueOnce(new Error('transient offline'))
      .mockResolvedValueOnce({ status: 403, ok: false, json: () => Promise.resolve({}) });
    vi.stubGlobal('fetch', fetchMock);

    const { result, unmount } = renderHook(() => useAuth());
    await waitFor(() => expect(result.current.user).toEqual(mockUser));

    await act(async () => {
      window.dispatchEvent(new Event('focus'));
      await Promise.resolve();
    });
    expect(result.current.user).toEqual(mockUser);

    await act(async () => {
      window.dispatchEvent(new Event('focus'));
    });
    await waitFor(() => expect(result.current.accessDenied).toBe(true));
    expect(result.current.user).toBeNull();

    unmount();
    window.dispatchEvent(new Event('focus'));
    expect(fetchMock).toHaveBeenCalledTimes(3);
  });

  it('ignores responses that settle after unmount', async () => {
    let resolveFetch!: (value: unknown) => void;
    let rejectFetch!: (reason: unknown) => void;

    vi.stubGlobal(
      'fetch',
      vi.fn().mockReturnValue(
        new Promise((resolve) => {
          resolveFetch = resolve;
        }),
      ),
    );
    const first = renderHook(() => useAuth());
    first.unmount();
    await act(async () => {
      resolveFetch({ status: 200, ok: true, json: () => Promise.resolve(mockUser) });
      await Promise.resolve();
    });

    vi.stubGlobal(
      'fetch',
      vi.fn().mockReturnValue(
        new Promise((_resolve, reject) => {
          rejectFetch = reject;
        }),
      ),
    );
    const second = renderHook(() => useAuth());
    second.unmount();
    await act(async () => {
      rejectFetch(new Error('late error'));
      await Promise.resolve();
    });

    expect(first.result.current.user).toBeNull();
    expect(second.result.current.user).toBeNull();
  });

  it('navigates on login and always clears state and redirects on logout', async () => {
    const loc = { ...window.location, href: '/dashboard/overview/' };
    vi.stubGlobal('location', loc);
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve(mockUser) })
      .mockResolvedValueOnce({ status: 204, ok: true, json: () => Promise.resolve({}) });
    vi.stubGlobal('fetch', fetchMock);

    const { result } = renderHook(() => useAuth());
    await waitFor(() => expect(result.current.user).toEqual(mockUser));

    result.current.login();
    expect(loc.href).toBe('/api/auth/login');

    await act(async () => {
      await result.current.logout();
    });
    expect(fetchMock).toHaveBeenLastCalledWith('/api/auth/logout', {
      method: 'POST',
      credentials: 'include',
    });
    expect(result.current.user).toBeNull();
    expect(loc.href).toBe('/dashboard/');
  });

  it('starts authenticated without fetching when NEXT_PUBLIC_MOCK_API is enabled', async () => {
    vi.stubEnv('NEXT_PUBLIC_MOCK_API', 'true');
    vi.resetModules();
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const { useAuth: useMockAuth } = await import('./useAuth');
    const { result } = renderHook(() => useMockAuth());

    expect(result.current.loading).toBe(false);
    expect(result.current.user).toEqual(mockUser);
    expect(result.current.isAuthenticated).toBe(true);
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
