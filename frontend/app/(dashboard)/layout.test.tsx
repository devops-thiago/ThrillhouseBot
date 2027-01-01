import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import DashboardLayout from './layout';
import { usePathname } from 'next/navigation';
import { useAuth } from '@/hooks/useAuth';
import { mockUser } from '@/lib/mock-data';

vi.mock('next/navigation', () => ({
  usePathname: vi.fn(),
}));

vi.mock('@/hooks/useAuth', () => ({
  useAuth: vi.fn(),
}));

vi.mock('@/lib/charts', () => ({}));

function authState(overrides: Partial<ReturnType<typeof useAuth>> = {}) {
  return {
    user: null,
    loading: false,
    accessDenied: false,
    unavailable: false,
    login: vi.fn(),
    logout: vi.fn(),
    isAuthenticated: false,
    ...overrides,
  } as ReturnType<typeof useAuth>;
}

describe('DashboardLayout', () => {
  const replace = vi.fn();

  beforeEach(() => {
    vi.mocked(usePathname).mockReturnValue('/overview');
    replace.mockReset();
    vi.stubGlobal('location', { ...window.location, replace });
  });

  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it('redirects to login and withholds children when unauthenticated', () => {
    vi.mocked(useAuth).mockReturnValue(authState());

    render(
      <DashboardLayout>
        <div>Secret dashboard</div>
      </DashboardLayout>,
    );

    expect(screen.getByText('Loading...')).toBeInTheDocument();
    expect(screen.queryByText('Secret dashboard')).not.toBeInTheDocument();
    expect(replace).toHaveBeenCalledWith('/dashboard/');
  });

  it('shows a loading state without redirecting while auth is still checking', () => {
    vi.mocked(useAuth).mockReturnValue(authState({ loading: true }));

    render(
      <DashboardLayout>
        <div>Secret dashboard</div>
      </DashboardLayout>,
    );

    expect(screen.getByText('Loading...')).toBeInTheDocument();
    expect(screen.queryByText('Secret dashboard')).not.toBeInTheDocument();
    expect(replace).not.toHaveBeenCalled();
  });

  it.each([
    ['unavailable', { unavailable: true }, 'Access check unavailable'],
    ['access denied', { accessDenied: true }, 'Access denied'],
  ])('renders %s gate with logout action and blocks children', async (_label, overrides, heading) => {
    const logout = vi.fn();
    vi.mocked(useAuth).mockReturnValue(authState({ ...overrides, logout }));

    render(
      <DashboardLayout>
        <div>Secret dashboard</div>
      </DashboardLayout>,
    );

    expect(screen.getByRole('heading', { name: heading })).toBeInTheDocument();
    expect(screen.queryByText('Secret dashboard')).not.toBeInTheDocument();
    expect(replace).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole('button', { name: 'Log out' }));
    expect(logout).toHaveBeenCalledTimes(1);
  });

  it('renders navigation, active link highlight, user info, children and footer when signed in', async () => {
    const logout = vi.fn();
    vi.mocked(usePathname).mockReturnValue('/sessions/');
    vi.mocked(useAuth).mockReturnValue(
      authState({ user: mockUser, isAuthenticated: true, logout }),
    );

    const { container } = render(
      <DashboardLayout>
        <div>Protected content</div>
      </DashboardLayout>,
    );

    expect(screen.getByText('Protected content')).toBeInTheDocument();
    expect(screen.getByText(mockUser.name)).toBeInTheDocument();
    const overviewLink = screen.getByRole('link', { name: 'Overview' });
    expect(overviewLink).toHaveAttribute('href', '/overview');
    expect(overviewLink.style.color).toBe('var(--text-muted)');
    const sessionsLink = screen.getByRole('link', { name: 'Sessions' });
    expect(sessionsLink.style.color).toBe('var(--accent)');
    expect(container.querySelector(`img[src="${mockUser.avatarUrl}"]`)).toBeInTheDocument();
    expect(screen.getByText(/Apache License 2\.0/)).toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: 'Log out' }));
    expect(logout).toHaveBeenCalledTimes(1);
  });

  it('omits the user avatar image when avatarUrl is empty', () => {
    vi.mocked(useAuth).mockReturnValue(
      authState({ user: { ...mockUser, avatarUrl: '' }, isAuthenticated: true }),
    );

    const { container } = render(
      <DashboardLayout>
        <div>Protected content</div>
      </DashboardLayout>,
    );

    const images = Array.from(container.querySelectorAll('img'));
    expect(images).toHaveLength(1);
    expect(images[0]).toHaveAttribute('src', '/dashboard/icon-32.png');
  });
});
