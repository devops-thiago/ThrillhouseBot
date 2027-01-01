import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import TokensPage from './page';
import { api } from '@/lib/api';
import { mockTokenData } from '@/lib/mock-data';

type TokenBarChartOptions = {
  plugins: {
    tooltip: {
      callbacks: {
        label: (ctx: { dataset: { label?: string }; parsed: { y: number | null } }) => string;
      };
    };
  };
  scales: {
    y: {
      ticks: {
        callback: (value: string | number) => string;
      };
    };
  };
};

let capturedBarOptions: TokenBarChartOptions | undefined;

vi.mock('react-chartjs-2', () => ({
  Bar: ({ options }: { options?: TokenBarChartOptions }) => {
    capturedBarOptions = options;
    return <div data-testid="bar-chart" />;
  },
}));

vi.mock('@/lib/api', () => ({
  api: vi.fn(),
}));

describe('TokensPage', () => {
  afterEach(() => cleanup());

  beforeEach(() => {
    capturedBarOptions = undefined;
    vi.mocked(api).mockReturnValue({
      tokens: vi.fn().mockResolvedValue(mockTokenData),
    } as unknown as ReturnType<typeof api>);
  });

  it('renders token analytics from mocked API data', async () => {
    render(<TokensPage />);

    await waitFor(() => {
      expect(screen.getByRole('heading', { name: 'Token Analytics' })).toBeInTheDocument();
    });

    expect(screen.getByText(mockTokenData.totalTokens.toLocaleString())).toBeInTheDocument();
    expect(screen.getByText('deepseek-chat')).toBeInTheDocument();
    expect(screen.getByTestId('bar-chart')).toBeInTheDocument();
  });

  it('shows an error and retry when the API fails', async () => {
    let calls = 0;
    const tokens = vi.fn().mockImplementation(() => {
      calls += 1;
      if (calls === 1) {
        return Promise.reject(new Error('API error: 503'));
      }
      return Promise.resolve(mockTokenData);
    });
    vi.mocked(api).mockReturnValue({ tokens } as unknown as ReturnType<typeof api>);

    render(<TokensPage />);

    await waitFor(() => {
      expect(screen.getByText('API error: 503')).toBeInTheDocument();
    });

    await userEvent.click(screen.getByRole('button', { name: 'Retry' }));

    await waitFor(() => {
      expect(screen.queryByRole('button', { name: 'Retry' })).not.toBeInTheDocument();
      expect(screen.getByTestId('bar-chart')).toBeInTheDocument();
    });
    expect(tokens.mock.calls.length).toBeGreaterThanOrEqual(2);
  });

  it('names the period select and reloads tokens for the chosen period', async () => {
    const tokens = vi.fn().mockResolvedValue(mockTokenData);
    vi.mocked(api).mockReturnValue({ tokens } as unknown as ReturnType<typeof api>);

    render(<TokensPage />);

    const select = await screen.findByRole('combobox', { name: 'Period' });
    await userEvent.selectOptions(select, 'day');

    await waitFor(() => {
      expect(tokens).toHaveBeenLastCalledWith('day');
    });
  });

  it('puts the chart titles one level below the page heading', async () => {
    render(<TokensPage />);

    await screen.findByRole('heading', { level: 1, name: 'Token Analytics' });

    expect(screen.getAllByRole('heading', { level: 2 }).map((h) => h.textContent)).toEqual([
      'Tokens by Model (Input vs Output)',
      'Model Breakdown',
    ]);
    expect(screen.queryByRole('heading', { level: 3 })).not.toBeInTheDocument();
  });

  it('formats token tooltip and y-axis tick numbers', async () => {
    render(<TokensPage />);

    await screen.findByTestId('bar-chart');

    expect(
      capturedBarOptions?.plugins.tooltip.callbacks.label({
        dataset: { label: 'Input Tokens' },
        parsed: { y: 120000 },
      }),
    ).toBe(`Input Tokens: ${(120000).toLocaleString()}`);
    expect(
      capturedBarOptions?.plugins.tooltip.callbacks.label({
        dataset: { label: 'Output Tokens' },
        parsed: { y: null },
      }),
    ).toBe('Output Tokens: 0');
    expect(capturedBarOptions?.scales.y.ticks.callback(40000)).toBe((40000).toLocaleString());
  });
});
