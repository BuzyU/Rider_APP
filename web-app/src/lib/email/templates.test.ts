import { describe, it, expect } from 'vitest';
import { buildTesterWelcomeEmail, buildWaitlistWelcomeEmail, escapeHtml } from './templates';

describe('WP-08: Email template HTML escaping', () => {
  it('escapes HTML injection payloads in tester welcome email name', () => {
    const payload = '<a/href="https://evil.example">Download_APK</a>';
    const { html } = buildTesterWelcomeEmail({
      name: payload,
      email: 'victim@example.com',
    });

    expect(html).not.toContain('<a/href="https://evil.example">');
    expect(html).toContain('&lt;a/href=&quot;https://evil.example&quot;&gt;Download_APK&lt;/a&gt;');
  });

  it('escapes HTML characters in waitlist email address', () => {
    const { html } = buildWaitlistWelcomeEmail('user+<b>xss</b>@example.com');
    expect(html).not.toContain('<b>xss</b>');
    expect(html).toContain('&lt;b&gt;xss&lt;/b&gt;');
  });

  it('escapeHtml encodes all five OWASP characters', () => {
    expect(escapeHtml(`& < > " '`)).toBe('&amp; &lt; &gt; &quot; &#39;');
  });
});
