import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError } from './api';

function respond(status: number, body: unknown = {}) {
  return vi.fn().mockResolvedValue({
    status,
    ok: status >= 200 && status < 300,
    json: () => Promise.resolve(body),
  });
}

describe('api', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
  });

  it('encodes the repository filter so it cannot add query parameters', async () => {
    const fetchMock = respond(200, { sessions: [], total: 0, page: 0, size: 20 });
    vi.stubGlobal('fetch', fetchMock);

    await api().sessions(0, 'acme/allowed&repository=acme/secret');

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/dashboard/sessions?page=0&size=20&repository=acme%2Fallowed%26repository%3Dacme%2Fsecret',
      { credentials: 'include' },
    );
  });

  it('omits the repository filter when none is given and appends installation when selected', async () => {
    const fetchMock = respond(200, { sessions: [], total: 0, page: 0, size: 20 });
    vi.stubGlobal('fetch', fetchMock);

    await api().sessions();
    expect(fetchMock).toHaveBeenLastCalledWith('/api/dashboard/sessions?page=0&size=20', {
      credentials: 'include',
    });

    await api().sessions(2, undefined, 42);
    expect(fetchMock).toHaveBeenLastCalledWith(
      '/api/dashboard/sessions?page=2&size=20&installation=42',
      { credentials: 'include' },
    );
  });

  it('fetches installations, summary, costs, tokens and session detail with credentials', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({
        status: 200,
        ok: true,
        json: () =>
          Promise.resolve({
            installations: [{ id: 1, account: 'acme', repositories: 2, installationWide: true }],
          }),
      })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ totalReviews: 5 }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ totalReviews: 2 }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ period: 'month' }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ period: 'week' }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ period: 'month' }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ period: 'day' }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ id: 9 }) });
    vi.stubGlobal('fetch', fetchMock);

    expect(await api().installations()).toEqual([
      { id: 1, account: 'acme', repositories: 2, installationWide: true },
    ]);
    expect(fetchMock).toHaveBeenNthCalledWith(1, '/api/dashboard/installations', {
      credentials: 'include',
    });

    await api().summary();
    expect(fetchMock).toHaveBeenNthCalledWith(2, '/api/dashboard/summary', {
      credentials: 'include',
    });

    await api().summary(99);
    expect(fetchMock).toHaveBeenNthCalledWith(3, '/api/dashboard/summary?installation=99', {
      credentials: 'include',
    });

    await api().costs();
    expect(fetchMock).toHaveBeenNthCalledWith(4, '/api/dashboard/costs?period=month', {
      credentials: 'include',
    });

    await api().costs('week');
    expect(fetchMock).toHaveBeenNthCalledWith(5, '/api/dashboard/costs?period=week', {
      credentials: 'include',
    });

    await api().tokens();
    expect(fetchMock).toHaveBeenNthCalledWith(6, '/api/dashboard/tokens?period=month', {
      credentials: 'include',
    });

    await api().tokens('day');
    expect(fetchMock).toHaveBeenNthCalledWith(7, '/api/dashboard/tokens?period=day', {
      credentials: 'include',
    });

    expect(await api().session(9)).toEqual({ id: 9 });
    expect(fetchMock).toHaveBeenNthCalledWith(8, '/api/dashboard/sessions/9', {
      credentials: 'include',
    });
  });

  it('redirects to login and throws Session expired on 401', async () => {
    const loc = { ...window.location, href: '/dashboard/sessions/' };
    vi.stubGlobal('location', loc);
    vi.stubGlobal('fetch', respond(401));

    await expect(api().summary()).rejects.toThrow('Session expired');
    expect(loc.href).toBe('/dashboard/');
  });

  it('uses the mock API when NEXT_PUBLIC_MOCK_API is true', async () => {
    vi.stubEnv('NEXT_PUBLIC_MOCK_API', 'true');
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const summary = await api().summary();
    expect(summary.totalReviews).toBeGreaterThan(0);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it.each([403, 404, 500])('rejects a %i answer with an ApiError carrying the status', async (status) => {
    vi.stubGlobal('fetch', respond(status));

    const error = await api()
      .session(7)
      .catch((e: unknown) => e);

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(status);
    expect((error as ApiError).message).toBe(`API error: ${status}`);
  });
});
