import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { fetchSocketTicket, socketUrl, useWebSocket } from './useWebSocket';

function respond(status: number, body: unknown = {}) {
  return vi.fn().mockResolvedValue({
    status,
    ok: status >= 200 && status < 300,
    json: () => Promise.resolve(body),
  });
}

describe('fetchSocketTicket', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('posts for a ticket with the session cookie', async () => {
    const fetchMock = respond(200, { ticket: 'abc' });
    vi.stubGlobal('fetch', fetchMock);

    expect(await fetchSocketTicket()).toEqual({ ticket: 'abc' });
    expect(fetchMock).toHaveBeenCalledWith('/api/auth/socket-ticket', {
      method: 'POST',
      credentials: 'include',
    });
  });

  it.each([401, 403])('stops reconnecting on a %i answer', async (status) => {
    vi.stubGlobal('fetch', respond(status, { error: 'denied' }));

    expect(await fetchSocketTicket()).toEqual({ ticket: null, retry: false });
  });

  it('retries on a 503, which the server sends when it could not reach GitHub', async () => {
    vi.stubGlobal('fetch', respond(503, { error: 'Could not check your access with GitHub.' }));

    expect(await fetchSocketTicket()).toEqual({ ticket: null, retry: true });
  });

  it.each([{}, { ticket: '' }, { ticket: 42 }])('stops reconnecting on a malformed body %j', async (body) => {
    vi.stubGlobal('fetch', respond(200, body));

    expect(await fetchSocketTicket()).toEqual({ ticket: null, retry: false });
  });

  it('stops reconnecting on an answer that is not JSON', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        status: 200,
        ok: true,
        json: () => Promise.reject(new SyntaxError('Unexpected token <')),
      }),
    );

    expect(await fetchSocketTicket()).toEqual({ ticket: null, retry: false });
  });

  it('retries when the request gets no answer', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));

    expect(await fetchSocketTicket()).toEqual({ ticket: null, retry: true });
  });
});

describe('socketUrl', () => {
  it('carries the ticket in the query string over wss on https', () => {
    expect(socketUrl({ protocol: 'https:', host: 'bot.example' }, 'a+b/c')).toBe(
      'wss://bot.example/ws/dashboard?ticket=a%2Bb%2Fc',
    );
  });

  it('uses ws on plain http', () => {
    expect(socketUrl({ protocol: 'http:', host: 'localhost:8080' }, 't')).toBe(
      'ws://localhost:8080/ws/dashboard?ticket=t',
    );
  });
});

describe('useWebSocket', () => {
  afterEach(() => {
    cleanup();
    vi.useRealTimers();
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
    vi.resetModules();
  });

  class FakeSocket {
    static OPEN = 1;
    static CONNECTING = 0;
    static CLOSED = 3;
    static opened: string[] = [];
    static instances: FakeSocket[] = [];
    readyState = FakeSocket.CONNECTING;
    closed = false;
    onopen: (() => void) | null = null;
    onmessage: ((e: { data: string }) => void) | null = null;
    onclose: (() => void) | null = null;
    onerror: (() => void) | null = null;
    constructor(url: string) {
      FakeSocket.opened.push(url);
      FakeSocket.instances.push(this);
    }
    close() {
      this.closed = true;
      this.readyState = FakeSocket.CLOSED;
    }
  }

  it('tries for a ticket again after a 503 instead of giving up', async () => {
    vi.useFakeTimers();
    FakeSocket.opened = [];
    FakeSocket.instances = [];
    vi.stubGlobal('WebSocket', FakeSocket);
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({ status: 503, ok: false, json: () => Promise.resolve({}) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ ticket: 't' }) });
    vi.stubGlobal('fetch', fetchMock);

    renderHook(() => useWebSocket());
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(FakeSocket.opened).toEqual([]);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(1000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(FakeSocket.opened).toHaveLength(1);
    expect(FakeSocket.opened[0]).toContain('ticket=t');
  });

  it('stops after a 401 and asks no more', async () => {
    vi.useFakeTimers();
    FakeSocket.opened = [];
    FakeSocket.instances = [];
    vi.stubGlobal('WebSocket', FakeSocket);
    const fetchMock = respond(401);
    vi.stubGlobal('fetch', fetchMock);

    renderHook(() => useWebSocket());
    await act(async () => {
      await vi.advanceTimersByTimeAsync(60_000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('handles open, messages, keepalive, malformed frames, error, reconnect and unmount cleanup', async () => {
    vi.useFakeTimers();
    FakeSocket.opened = [];
    FakeSocket.instances = [];
    vi.stubGlobal('WebSocket', FakeSocket);
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ ticket: 't1' }) })
      .mockResolvedValueOnce({ status: 200, ok: true, json: () => Promise.resolve({ ticket: 't2' }) });
    vi.stubGlobal('fetch', fetchMock);

    const onEvent = vi.fn();
    const { result, unmount } = renderHook(() => useWebSocket(onEvent));
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });

    const ws1 = FakeSocket.instances[0];
    act(() => {
      ws1.readyState = FakeSocket.OPEN;
      ws1.onopen?.();
    });
    expect(result.current.connected).toBe(true);

    const sampleEvent = {
      type: 'review.started',
      sessionId: 1,
      repository: 'devops-thiago/ThrillhouseBot',
      prNumber: 12,
      prTitle: 'Test PR',
      commitSha: 'abc1234',
      timestamp: '2026-07-01T00:00:00Z',
      data: {},
    };
    act(() => {
      ws1.onmessage?.({ data: JSON.stringify({ ...sampleEvent, type: 'keepalive' }) });
      ws1.onmessage?.({ data: 'not-json{' });
      ws1.onmessage?.({ data: JSON.stringify(sampleEvent) });
    });

    expect(onEvent).toHaveBeenCalledTimes(1);
    expect(onEvent).toHaveBeenCalledWith(sampleEvent);
    expect(result.current.events).toEqual([sampleEvent]);

    act(() => {
      ws1.onerror?.();
    });
    expect(ws1.closed).toBe(true);

    act(() => {
      ws1.onclose?.();
    });
    expect(result.current.connected).toBe(false);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(1000);
    });
    expect(FakeSocket.instances).toHaveLength(2);

    const ws2 = FakeSocket.instances[1];
    unmount();
    expect(ws2.closed).toBe(true);

    // Late callbacks after unmount are ignored and close any stray socket.
    act(() => {
      ws2.onopen?.();
      ws2.onclose?.();
    });
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('clears a scheduled reconnect timer on unmount and ignores late ticket answers', async () => {
    vi.useFakeTimers();
    FakeSocket.opened = [];
    FakeSocket.instances = [];
    vi.stubGlobal('WebSocket', FakeSocket);

    let resolveTicket!: (value: unknown) => void;
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce({ status: 503, ok: false, json: () => Promise.resolve({}) })
      .mockReturnValueOnce(
        new Promise((resolve) => {
          resolveTicket = resolve;
        }),
      );
    vi.stubGlobal('fetch', fetchMock);

    const first = renderHook(() => useWebSocket());
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    first.unmount();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000);
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);

    const second = renderHook(() => useWebSocket());
    second.unmount();
    await act(async () => {
      resolveTicket({ status: 200, ok: true, json: () => Promise.resolve({ ticket: 'late' }) });
      await Promise.resolve();
    });
    expect(FakeSocket.opened).toEqual([]);
  });

  it('emits mock events oldest-first and stays connected when NEXT_PUBLIC_MOCK_API is enabled', async () => {
    vi.stubEnv('NEXT_PUBLIC_MOCK_API', 'true');
    vi.resetModules();
    const { useWebSocket: useMockWebSocket } = await import('./useWebSocket');

    const received: string[] = [];
    const { result } = renderHook(() =>
      useMockWebSocket((event) => {
        received.push(event.type);
      }),
    );

    expect(result.current.connected).toBe(true);
    expect(result.current.events.length).toBeGreaterThan(0);
    expect(received[0]).toBe(result.current.events.at(-1)?.type);
  });
});
