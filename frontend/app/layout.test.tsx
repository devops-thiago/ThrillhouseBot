import { renderToString } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import RootLayout, { metadata } from './layout';

describe('RootLayout', () => {
  it('defines dashboard metadata and renders the document shell with its children', () => {
    expect(metadata.title).toBe('ThrillhouseBot Dashboard');
    expect(metadata.icons).toEqual({ icon: '/dashboard/favicon.png' });

    const html = renderToString(
      <RootLayout>
        <main>Dashboard content</main>
      </RootLayout>,
    );

    expect(html).toContain('<html lang="en">');
    expect(html).toContain('<body><main>Dashboard content</main></body>');
  });
});
