import React from 'react';
import Link from 'next/link';

export default function PrivacyPolicy() {
  return (
    <div className="container" style={{ paddingTop: '6rem', paddingBottom: '6rem', maxWidth: '840px' }}>
      <Link href="/" className="btn btn-secondary" style={{ marginBottom: '2.5rem' }}>
        &larr; Back to Home
      </Link>
      
      <h1 style={{ fontSize: 'clamp(2rem, 4vw, 3rem)', marginBottom: '1rem', letterSpacing: '-0.03em' }}>
        Privacy Policy
      </h1>
      <p style={{ color: 'var(--text-secondary)', marginBottom: '3rem', fontSize: '1rem' }}>
        Last updated: October 2026
      </p>

      <div style={{ color: 'var(--text-primary)', lineHeight: '1.8', display: 'flex', flexDirection: 'column', gap: '2rem' }}>
        <section>
          <h2 style={{ fontSize: '1.5rem', marginBottom: '0.75rem', fontWeight: 600 }}>1. Introduction</h2>
          <p style={{ color: 'var(--text-secondary)' }}>
            RiderVoice (&quot;we&quot;, &quot;our&quot;, or &quot;us&quot;) is committed to protecting your privacy while delivering reliable group voice comms and ride telemetry. This Privacy Policy outlines what information we collect, how it is used, and how your data is safeguarded when using our website and mobile application.
          </p>
        </section>

        <section>
          <h2 style={{ fontSize: '1.5rem', marginBottom: '0.75rem', fontWeight: 600 }}>2. Voice Intercom Privacy</h2>
          <p style={{ color: 'var(--text-secondary)' }}>
            Your voice communications are streamed in real time between connected riders in a room. <strong>We do not record, transcribe, or store your voice conversations on our servers.</strong> Voice channels are encrypted in transit using industry-standard WebRTC protocols.
          </p>
        </section>

        <section>
          <h2 style={{ fontSize: '1.5rem', marginBottom: '0.75rem', fontWeight: 600 }}>3. Information We Collect &amp; Store</h2>
          <ul style={{ color: 'var(--text-secondary)', paddingLeft: '1.5rem', display: 'flex', flexDirection: 'column', gap: '0.5rem' }}>
            <li><strong>Account, Squad &amp; Waitlist Data:</strong> Email address, display name, @handle, optional bike model/bio, phone number (if provided), squad friendships, and push notification device tokens (FCM).</li>
            <li><strong>Location &amp; Persisted Ride History:</strong> With your permission, live GPS coordinates are shared with convoy members during active rides, included in emergency SOS alerts, and persisted in your ride history (route coordinates, distance, timestamps, and convoy events) when you save or sync a ride.</li>
            <li><strong>Optional Network Diagnostics:</strong> Only when enabled by your convoy host and not opted out in Settings, we collect network latency/loss/jitter, connection events, rider handles, and device battery/thermal metrics to debug call drops. Diagnostic runs are retained for 30 days and then purged.</li>
          </ul>
        </section>

        <section>
          <h2 style={{ fontSize: '1.5rem', marginBottom: '0.75rem', fontWeight: 600 }}>4. Third-Party Processors &amp; How We Use Information</h2>
          <p style={{ color: 'var(--text-secondary)' }}>
            We use your data solely to operate RiderVoice convoy voice rooms, offline mesh handoffs, ride history sync, emergency SOS alerts, and beta rollout updates. To deliver these services, data is processed by Firebase Authentication &amp; Cloud Messaging (Google), LiveKit WebRTC media servers, Supabase/PostgreSQL database hosting, Google Maps/Places (for map tiles and route lookup), and our SMTP mail provider. <strong>We never sell your personal information or location history to advertisers.</strong>
          </p>
        </section>

        <section>
          <h2 style={{ fontSize: '1.5rem', marginBottom: '0.75rem', fontWeight: 600 }}>5. Data Security, Retention &amp; Deletion</h2>
          <p style={{ color: 'var(--text-secondary)' }}>
            We protect stored data with encrypted transport (HTTPS/WSS), role-restricted database access, and authenticated API endpoints. You can delete your account and associated server records directly inside the Android app (Settings &rarr; Account &rarr; Delete Account) or by contacting us at the email below.
          </p>
        </section>

        <section>
          <h2 style={{ fontSize: '1.5rem', marginBottom: '0.75rem', fontWeight: 600 }}>6. Contact Us</h2>
          <p style={{ color: 'var(--text-secondary)' }}>
            If you have questions regarding this Privacy Policy, reach out to our team at <a href="mailto:code4changeteam@gmail.com" style={{ color: 'var(--safety-orange)', textDecoration: 'underline' }}>code4changeteam@gmail.com</a>.
          </p>
        </section>
      </div>
    </div>
  );
}
