import { createMockApi } from './mock-data';

export interface SessionSummary {
  totalReviews: number;
  completedReviews: number;
  degradedReviews?: number;
  failedReviews: number;
  supersededReviews?: number;
  skippedReviews?: number;
  totalCost: number;
  topModel: string;
}

export interface CostData {
  period: string;
  totalCost: number;
  byModel: { model: string; count: number; cost: number }[];
}

export interface TokenData {
  period: string;
  totalTokens: number;
  byModel: {
    model: string;
    count: number;
    inputTokens: number;
    outputTokens: number;
    totalTokens: number;
  }[];
}

export interface SessionListItem {
  id: number;
  repository: string;
  prNumber: number;
  prTitle: string;
  /** The pull request's page on the GitHub web address the server is configured with. */
  pullRequestUrl: string;
  model: string;
  inputTokens: number;
  outputTokens: number;
  cost: number;
  /** True when the model had no pricing entry, so the $0 cost is unknown rather than free. */
  pricingMissing: boolean;
  durationMs: number;
  criticalFindings: number;
  highFindings: number;
  mediumFindings: number;
  lowFindings: number;
  status: string;
  /** What started the review: `event`, `command` or `restart`; null on sessions from before it was stored. */
  startedBy?: string | null;
  failureCategory?: string | null;
  degradedReasons?: string[];
  timestamp: string;
}

/** One installation of the App the signed-in user can read, for the installation filter. */
export interface InstallationOption {
  id: number;
  account: string;
  repositories: number;
  installationWide: boolean;
}

export interface SessionDetail extends SessionListItem {
  commitSha: string;
  /** Model calls that failed during the review, retried or not; not an error on its own. */
  failedModelCalls?: number;
  errorMessage?: string | null;
  aiResponseJson?: string | null;
}

const BASE = '';

/** A non-2xx API answer, keeping the status so pages can tell "not found" from a failure. */
export class ApiError extends Error {
  constructor(readonly status: number) {
    super(`API error: ${status}`);
    this.name = 'ApiError';
  }
}

async function fetchJson<T>(url: string): Promise<T> {
  const res = await fetch(BASE + url, { credentials: 'include' });
  if (res.status === 401) {
    // Session expired or invalid: send the user back to the login page instead of
    // leaving the dashboard stuck on empty cards or a permanent loading state
    if (typeof window !== 'undefined') window.location.href = '/dashboard/';
    throw new Error('Session expired');
  }
  if (!res.ok) throw new ApiError(res.status);
  return res.json();
}

/** The `installation` query parameter, or nothing when every installation is shown. */
export function installationParam(installation?: number | null, separator = '&'): string {
  return installation == null ? '' : `${separator}installation=${installation}`;
}

function realApi() {
  return {
    installations: () =>
      fetchJson<{ installations: InstallationOption[] }>('/api/dashboard/installations').then(
        (data) => data.installations,
      ),
    summary: (installation?: number | null) =>
      fetchJson<SessionSummary>(`/api/dashboard/summary${installationParam(installation, '?')}`),
    costs: (period = 'month') => fetchJson<CostData>(`/api/dashboard/costs?period=${period}`),
    tokens: (period = 'month') => fetchJson<TokenData>(`/api/dashboard/tokens?period=${period}`),
    sessions: (page = 0, repo?: string, installation?: number | null) =>
      fetchJson<{ sessions: SessionListItem[]; total: number; page: number; size: number }>(
        `/api/dashboard/sessions?page=${page}&size=20${repo ? `&repository=${encodeURIComponent(repo)}` : ''}${installationParam(installation)}`,
      ),
    session: (id: number) => fetchJson<SessionDetail>(`/api/dashboard/sessions/${id}`),
  };
}

export function api() {
  if (process.env.NEXT_PUBLIC_MOCK_API === 'true') {
    return createMockApi();
  }
  return realApi();
}
