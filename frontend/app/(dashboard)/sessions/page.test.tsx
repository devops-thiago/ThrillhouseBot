import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SessionsPage from './page';
import { api, ApiError } from '@/lib/api';
import { mockSessionDetail, mockSessions } from '@/lib/mock-data';

vi.mock('@/lib/api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/lib/api')>()),
  api: vi.fn(),
}));

const installationFilter = vi.hoisted(() => ({
  installations: [] as { id: number; account: string; repositories: number; installationWide: boolean }[],
  installation: null as number | null,
  setInstallation: vi.fn(),
}));

vi.mock('@/hooks/useInstallationFilter', () => ({
  useInstallationFilter: () => installationFilter,
}));

function listPage(overrides: Partial<{ total: number; page: number }> = {}) {
  return {
    sessions: mockSessions,
    total: overrides.total ?? mockSessions.length,
    page: overrides.page ?? 0,
    size: 20,
  };
}

describe('SessionsPage', () => {
  afterEach(() => {
    cleanup();
    window.history.replaceState(null, '', '/');
  });

  beforeEach(() => {
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session: vi.fn().mockResolvedValue(mockSessionDetail),
    } as unknown as ReturnType<typeof api>);
  });

  it('renders session rows once the list API resolves', async () => {
    render(<SessionsPage />);

    expect(screen.getByText('Loading...')).toBeInTheDocument();

    await screen.findByText('#12');

    expect(screen.getByText('devops-thiago/ThrillhouseBot')).toBeInTheDocument();
    expect(screen.getByText('deepseek-chat')).toBeInTheDocument();
  });

  it('links both pull request links to the address the server sends', async () => {
    const pullRequestUrl = 'https://github.example.com/devops-thiago/ThrillhouseBot/pull/12';
    window.history.replaceState(null, '', '/?id=1');
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue({ ...listPage(), sessions: [{ ...mockSessions[0], pullRequestUrl }] }),
      session: vi.fn().mockResolvedValue({ ...mockSessionDetail, pullRequestUrl }),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    const row = await screen.findByRole('link', { name: '#12' });
    const detail = await screen.findByRole('link', { name: /^#12 .+Add dashboard charts$/ });
    expect(row).toHaveAttribute('href', pullRequestUrl);
    expect(detail).toHaveAttribute('href', pullRequestUrl);
  });

  it('shows an error with retry when the list API fails, then recovers', async () => {
    let calls = 0;
    const sessions = vi.fn().mockImplementation(() => {
      calls += 1;
      if (calls === 1) {
        return Promise.reject(new Error('API error: 500'));
      }
      return Promise.resolve(listPage());
    });
    vi.mocked(api).mockReturnValue({
      sessions,
      session: vi.fn().mockResolvedValue(mockSessionDetail),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => {
      expect(screen.getByText(/API error: 500/)).toBeInTheDocument();
    });

    await userEvent.click(screen.getByRole('button', { name: 'Retry' }));

    await waitFor(() => {
      expect(screen.queryByRole('button', { name: 'Retry' })).not.toBeInTheDocument();
      expect(screen.getByText('#12')).toBeInTheDocument();
    });
    expect(sessions.mock.calls.length).toBeGreaterThanOrEqual(2);
  });

  it('loads session detail when a row is selected and reflects it in the URL', async () => {
    const session = vi.fn().mockResolvedValue(mockSessionDetail);
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session,
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);
    await waitFor(() => {
      expect(screen.getByText('#12')).toBeInTheDocument();
    });

    await userEvent.click(screen.getByRole('button', { name: 'View' }));

    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Session #1' })).toBeInTheDocument();
    });
    expect(session).toHaveBeenCalledWith(1);
    // Selecting deep-links the row so the panel survives a reload/share.
    expect(new URLSearchParams(window.location.search).get('id')).toBe('1');

    const panel = screen.getByRole('heading', { name: 'Session #1' }).parentElement!.parentElement!;
    expect(within(panel).getByText('abc1234')).toBeInTheDocument();
  });

  it('opens the detail panel straight from an ?id= deep link', async () => {
    window.history.replaceState(null, '', '/?id=1');
    const session = vi.fn().mockResolvedValue(mockSessionDetail);
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session,
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Session #1' })).toBeInTheDocument();
    });
    expect(session).toHaveBeenCalledWith(1);
  });

  async function openDetail(detail: typeof mockSessionDetail) {
    window.history.replaceState(null, '', '/?id=1');
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session: vi.fn().mockResolvedValue(detail),
    } as unknown as ReturnType<typeof api>);
    render(<SessionsPage />);
    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Session #1' })).toBeInTheDocument();
    });
  }

  it('counts a completed session as its risk table does, not by the stored summary total', async () => {
    // #1323: the stored round holds one finding and an old summary total of 1, while the posted
    // risk table counted the 3 findings still open (1 high, 2 medium).
    await openDetail({
      ...mockSessionDetail,
      aiResponseJson: JSON.stringify({
        findings: [{ risk: 'high', file: 'a.ts', line: 1, title: 'One', description: 'd' }],
        summary: { total_findings: 1 },
      }),
    });

    expect(screen.getByText('3 findings')).toBeInTheDocument();
  });

  it('counts the stored findings of a session that did not complete', async () => {
    await openDetail({
      ...mockSessionDetail,
      status: 'failed',
      aiResponseJson: JSON.stringify({
        findings: [{ risk: 'high', file: 'a.ts', line: 1, title: 'One', description: 'd' }],
        summary: {},
      }),
    });

    expect(screen.getByText('1 finding')).toBeInTheDocument();
  });

  it('counts no findings for a failed session that stored none', async () => {
    await openDetail({
      ...mockSessionDetail,
      status: 'failed',
      aiResponseJson: JSON.stringify({ summary: {} }),
    });

    expect(screen.getByText('0 findings')).toBeInTheDocument();
  });

  it('shows the failed model calls of a session that needed retries, and no error', async () => {
    // #1417: a retried call is a count on a completed session, not an error message.
    await openDetail({ ...mockSessionDetail, status: 'completed', failedModelCalls: 2, errorMessage: null });

    expect(screen.getByText('Failed model calls')).toBeInTheDocument();
    expect(screen.getByText('2')).toBeInTheDocument();
    expect(screen.queryByText('Error')).not.toBeInTheDocument();
  });

  it('leaves the failed model calls out when every call succeeded', async () => {
    await openDetail({ ...mockSessionDetail, failedModelCalls: 0 });

    expect(screen.queryByText('Failed model calls')).not.toBeInTheDocument();
  });

  it('says the result could not be stored for a session whose result was lost', async () => {
    await openDetail({ ...mockSessionDetail, aiResponseJson: 'null' });

    expect(screen.getByText(/The result of this review could not be stored\./)).toBeInTheDocument();
    expect(screen.queryByText('The model returned no findings.')).not.toBeInTheDocument();
  });

  it('says the model returned no findings for a session that stored none', async () => {
    await openDetail({ ...mockSessionDetail, aiResponseJson: JSON.stringify({ findings: [] }) });

    expect(screen.getByText('The model returned no findings.')).toBeInTheDocument();
    expect(screen.queryByText(/could not be stored/)).not.toBeInTheDocument();
  });

  it('shows the overall assessment when the session has one', async () => {
    await openDetail({
      ...mockSessionDetail,
      aiResponseJson: JSON.stringify({ findings: [], summary: { overall_assessment: 'Looks solid.' } }),
    });

    expect(screen.getByText('Looks solid.')).toBeInTheDocument();
  });

  it('ignores a non-numeric ?id= rather than requesting it', async () => {
    window.history.replaceState(null, '', '/?id=not-a-number');
    const session = vi.fn().mockResolvedValue(mockSessionDetail);
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session,
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => {
      expect(screen.getByText('#12')).toBeInTheDocument();
    });
    expect(screen.queryByRole('heading', { name: /^Session #/ })).not.toBeInTheDocument();
    expect(session).not.toHaveBeenCalled();
  });

  it('reports a detail fetch failure inside the panel', async () => {
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session: vi.fn().mockRejectedValue(new Error('detail boom')),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);
    await waitFor(() => {
      expect(screen.getByText('#12')).toBeInTheDocument();
    });

    await userEvent.click(screen.getByRole('button', { name: 'View' }));

    await waitFor(() => {
      expect(screen.getByText('Could not load session details.')).toBeInTheDocument();
    });
  });

  it('shows a not-found message, and nothing of the session, when the API answers 404', async () => {
    // The API answers 404 for a session in a repository this login cannot read.
    window.history.replaceState(null, '', '/?id=77');
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue({ sessions: [], total: 0, page: 0, size: 20 }),
      session: vi.fn().mockRejectedValue(new ApiError(404)),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => {
      expect(
        screen.getByText(
          'Session not found, or it belongs to a repository you do not have access to.',
        ),
      ).toBeInTheDocument();
    });
    expect(screen.queryByText('Repository')).not.toBeInTheDocument();
    expect(screen.queryByText('Model output')).not.toBeInTheDocument();
  });

  it('renders exactly the rows and total the API scoped to the login', async () => {
    const own = mockSessions.filter((s) => s.repository === 'devops-thiago/ThrillhouseBot');
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue({ sessions: own.slice(0, 1), total: 1, page: 0, size: 20 }),
      session: vi.fn().mockResolvedValue(mockSessionDetail),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await screen.findByText('Page 1 of 1');
    expect(screen.getAllByRole('button', { name: 'View' })).toHaveLength(1);
  });

  it('pages forward when the total exceeds one page', async () => {
    const sessions = vi.fn().mockResolvedValue(listPage({ total: 45 }));
    vi.mocked(api).mockReturnValue({
      sessions,
      session: vi.fn().mockResolvedValue(mockSessionDetail),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);
    await waitFor(() => {
      expect(screen.getByText('Page 1 of 3')).toBeInTheDocument();
    });

    expect(screen.getByRole('button', { name: '← Previous' })).toBeDisabled();

    await userEvent.click(screen.getByRole('button', { name: 'Next →' }));

    await waitFor(() => {
      expect(screen.getByText('Page 2 of 3')).toBeInTheDocument();
    });
    expect(sessions).toHaveBeenLastCalledWith(1, undefined, null);
  });

  it('displays failure categories and degraded reasons on session rows and details', async () => {
    window.history.replaceState(null, '', '/?id=2');
    const sessions = [
      {
        ...mockSessions[0],
        id: 2,
        status: 'completed_degraded',
        failureCategory: null,
        degradedReasons: ['verifier_failed_open', 'summary_degraded'],
      },
      {
        ...mockSessions[0],
        id: 3,
        prNumber: 13,
        status: 'failed',
        failureCategory: 'provider_key_rejected',
      },
      {
        ...mockSessions[0],
        id: 4,
        prNumber: 14,
        status: 'superseded',
        failureCategory: 'superseded',
      },
      {
        ...mockSessions[0],
        id: 5,
        prNumber: 15,
        status: 'skipped',
        failureCategory: null,
      },
    ];
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue({ sessions, total: sessions.length, page: 0, size: 20 }),
      session: vi.fn().mockResolvedValue({
        ...mockSessionDetail,
        id: 2,
        status: 'completed_degraded',
        highFindings: 2,
        mediumFindings: 1,
        lowFindings: 0,
        failureCategory: null,
        degradedReasons: ['verifier_failed_open', 'summary_degraded'],
      }),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => {
      expect(screen.getByText('Degraded review')).toBeInTheDocument();
    });
    expect(screen.getByText('verifier_failed_open')).toBeInTheDocument();
    expect(screen.getByText('summary_degraded')).toBeInTheDocument();
    expect(screen.getByText('degraded')).toBeInTheDocument();
    expect(screen.getByText('provider_key_rejected')).toBeInTheDocument();
    expect(screen.getByText('superseded')).toBeInTheDocument();
    expect(screen.queryByText('⏳')).not.toBeInTheDocument();
  });

  it('shows the Category field inside the detail drawer when a failed session has one', async () => {
    window.history.replaceState(null, '', '/?id=3');
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue(listPage()),
      session: vi.fn().mockResolvedValue({
        ...mockSessionDetail,
        id: 3,
        status: 'failed',
        failureCategory: 'provider_unavailable',
        degradedReasons: [],
        errorMessage: '503 Service Unavailable',
      }),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => {
      expect(screen.getByText('Category')).toBeInTheDocument();
    });
    expect(screen.getByText('provider_unavailable')).toBeInTheDocument();
    expect(screen.getByText('503 Service Unavailable')).toBeInTheDocument();
  });

  it('tells the re-run of an interrupted review from any other review', async () => {
    await openDetail({ ...mockSessionDetail, id: 5, startedBy: 'restart' });

    expect(
      screen.getByText('The bot, after a restart interrupted the review')
    ).toBeInTheDocument();
  });

  it('does not say what started a review that an event started', async () => {
    await openDetail({ ...mockSessionDetail, id: 6, startedBy: 'event' });

    expect(screen.queryByText('Started by')).not.toBeInTheDocument();
  });

  it('shows superseded and skipped stand-down messages as a neutral Outcome note rather than an Error box', async () => {
    await openDetail({
      ...mockSessionDetail,
      id: 4,
      status: 'superseded',
      failureCategory: 'superseded',
      degradedReasons: [],
      errorMessage: 'Superseded: the PR head moved to d4389d2',
    });

    expect(screen.getByText('Outcome')).toBeInTheDocument();
    expect(screen.getByText('Superseded: the PR head moved to d4389d2')).toBeInTheDocument();
    expect(screen.queryByText('Error')).not.toBeInTheDocument();
  });

  it('disables paging when a single page holds every session', async () => {
    render(<SessionsPage />);

    await waitFor(() => {
      expect(screen.getByText('Page 1 of 1')).toBeInTheDocument();
    });
    expect(screen.getByRole('button', { name: '← Previous' })).toBeDisabled();
    expect(screen.getByRole('button', { name: 'Next →' })).toBeDisabled();
  });

  it('closes the detail drawer via Close button and overlay click, and pages back to previous', async () => {
    const sessions = vi.fn().mockResolvedValue(listPage({ total: 45 }));
    vi.mocked(api).mockReturnValue({
      sessions,
      session: vi.fn().mockResolvedValue(mockSessionDetail),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);
    await screen.findByText('Page 1 of 3');

    await userEvent.click(screen.getByRole('button', { name: 'Next →' }));
    await screen.findByText('Page 2 of 3');
    await userEvent.click(screen.getByRole('button', { name: '← Previous' }));
    await screen.findByText('Page 1 of 3');

    await userEvent.click(screen.getByRole('button', { name: 'View' }));
    await screen.findByRole('heading', { name: 'Session #1' });

    // Clicking inside the panel keeps it open.
    await userEvent.click(screen.getByRole('heading', { name: 'Session #1' }));
    expect(screen.getByRole('heading', { name: 'Session #1' })).toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: 'Close' }));
    expect(screen.queryByRole('heading', { name: 'Session #1' })).not.toBeInTheDocument();
    expect(new URLSearchParams(window.location.search).get('id')).toBeNull();

    // Clicking the backdrop overlay also closes the drawer.
    await userEvent.click(screen.getByRole('button', { name: 'View' }));
    const heading = await screen.findByRole('heading', { name: 'Session #1' });
    const overlay = heading.parentElement!.parentElement!.parentElement!;
    await userEvent.click(overlay);
    expect(screen.queryByRole('heading', { name: 'Session #1' })).not.toBeInTheDocument();
  });

  it('renders unpriced sessions, running fallback, suggestions, missing output and invalid JSON', async () => {
    const unpricedRow = {
      ...mockSessions[0],
      id: 9,
      model: '',
      status: 'running',
      pricingMissing: true,
    };
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockResolvedValue({ sessions: [unpricedRow], total: 1, page: 0, size: 20 }),
      session: vi.fn().mockResolvedValue({
        ...mockSessionDetail,
        id: 9,
        model: '',
        pricingMissing: true,
        aiResponseJson: JSON.stringify({
          findings: [
            {
              risk: 'high',
              file: 'src/app.ts',
              line: 12,
              title: 'Check null',
              description: 'Guard before dereference.',
              suggestion_old: 'x.foo()',
              suggestion_new: 'x?.foo()',
            },
          ],
        }),
      }),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);
    await screen.findByText('no pricing');
    expect(screen.getByText('⏳')).toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: 'View' }));
    await screen.findByText('unknown — no pricing configured for this model');
    expect(screen.getByText('Check null')).toBeInTheDocument();
    expect(screen.getByText(/- x\.foo\(\)/)).toBeInTheDocument();
  });

  it('handles missing and malformed aiResponseJson gracefully in the detail drawer', async () => {
    await openDetail({ ...mockSessionDetail, aiResponseJson: null });
    expect(screen.getByText(/No model output was stored for this session\./)).toBeInTheDocument();

    cleanup();
    await openDetail({ ...mockSessionDetail, aiResponseJson: '{not-valid-json' });
    expect(screen.getByText('{not-valid-json')).toBeInTheDocument();
  });

  it('shows a fallback error message when the list API rejects with a non-Error value', async () => {
    vi.mocked(api).mockReturnValue({
      sessions: vi.fn().mockRejectedValue('boom'),
      session: vi.fn().mockResolvedValue(mockSessionDetail),
    } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);
    await screen.findByText(/Could not load sessions: Failed to load sessions/);
  });
});

describe('SessionsPage installation filter', () => {
  afterEach(() => {
    installationFilter.installations = [];
    installationFilter.installation = null;
    cleanup();
  });

  it('asks for the selected installation and offers every readable one', async () => {
    installationFilter.installations = [
      { id: 1, account: 'acme', repositories: 3, installationWide: true },
      { id: 2, account: 'globex', repositories: 1, installationWide: false },
    ];
    installationFilter.installation = 2;
    const sessions = vi.fn().mockResolvedValue(listPage());
    vi.mocked(api).mockReturnValue({ sessions } as unknown as ReturnType<typeof api>);

    render(<SessionsPage />);

    await waitFor(() => expect(sessions).toHaveBeenCalledWith(0, undefined, 2));
    const picker = screen.getByLabelText('Installation');
    expect(within(picker).getAllByRole('option').map((o) => o.textContent)).toEqual([
      'All installations',
      'acme',
      'globex',
    ]);
    await userEvent.selectOptions(picker, '');
    expect(installationFilter.setInstallation).toHaveBeenCalledWith(null);
  });
});
