import { describe, it, expect, vi, beforeEach } from "vitest";
import { NextResponse } from "next/server";

const mockCookieSet = vi.fn();
const mockCookieGet = vi.fn();
const mockVerifySessionCookie = vi.fn();
const mockRevokeRefreshTokens = vi.fn();
const mockRequireAdmin = vi.fn();
const mockFrom = vi.fn();
const mockSendSmtpMail = vi.fn();

vi.mock("next/headers", () => ({
  cookies: vi.fn(async () => ({
    set: mockCookieSet,
    get: mockCookieGet,
  })),
}));

vi.mock("@/utils/firebase/admin", () => ({
  adminAuth: () => ({
    verifySessionCookie: mockVerifySessionCookie,
    revokeRefreshTokens: mockRevokeRefreshTokens,
  }),
}));

vi.mock("@/lib/auth/requireAdmin", () => ({
  requireAdmin: () => mockRequireAdmin(),
}));

vi.mock("@/utils/supabase/admin", () => ({
  supabaseAdmin: {
    from: (...args: unknown[]) => mockFrom(...args),
  },
}));

vi.mock("@/lib/email/smtpClient", () => ({
  sendSmtpMail: (...args: unknown[]) => mockSendSmtpMail(...args),
}));

import { POST as rolePost } from "./users/role/route";
import { POST as logoutPost } from "./logout/route";
import { POST as settingsPost } from "./settings/route";
import { POST as waitlistPost } from "../waitlist/route";
import { POST as testerPost } from "../tester-application/route";
import { rateLimit, resetRateLimits } from "@/lib/rateLimit";

describe("WP-24: Web security, DB insert IDs, admin logout/role & rate limiter", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    resetRateLimits();
    mockSendSmtpMail.mockResolvedValue({ success: true, messageId: "msg-1" });
  });

  it("POST /api/admin/users/role rejects self-demotion with 400", async () => {
    mockRequireAdmin.mockResolvedValue({ uid: "admin-1", email: "a@test.com", role: "ADMIN" });

    const req = new Request("http://localhost/api/admin/users/role", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ id: "admin-1", role: "CUSTOMER" }),
    });
    const res = await rolePost(req);
    expect(res.status).toBe(400);
    expect(mockFrom).not.toHaveBeenCalled();
  });

  it("POST /api/admin/logout clears both __session and rv_admin and calls revokeRefreshTokens", async () => {
    mockCookieGet.mockReturnValue({ value: "valid-session-cookie" });
    mockVerifySessionCookie.mockResolvedValue({ uid: "admin-42" });
    mockRevokeRefreshTokens.mockResolvedValue(undefined);

    const res = await logoutPost();
    expect(res.status).toBe(200);
    expect(mockVerifySessionCookie).toHaveBeenCalledWith("valid-session-cookie");
    expect(mockRevokeRefreshTokens).toHaveBeenCalledWith("admin-42");

    const clearedNames = mockCookieSet.mock.calls.map((c) => c[0]);
    expect(clearedNames).toContain("__session");
    expect(clearedNames).toContain("rv_admin");
    for (const call of mockCookieSet.mock.calls) {
      expect(call[1]).toBe("");
      expect(call[2].maxAge).toBe(0);
    }
  });

  it("POST /api/admin/settings passes updated_at on upsert", async () => {
    mockRequireAdmin.mockResolvedValue({ uid: "admin-1", role: "ADMIN" });
    const mockUpsert = vi.fn().mockResolvedValue({ error: null });
    mockFrom.mockReturnValue({ upsert: mockUpsert });

    const req = new Request("http://localhost/api/admin/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ alertThreshold: 5, latencyTargetMs: 120, policyNote: "ok" }),
    });
    const res = await settingsPost(req);
    expect(res.status).toBe(200);
    expect(mockUpsert).toHaveBeenCalledTimes(1);
    const upsertedRow = mockUpsert.mock.calls[0][0];
    expect(typeof upsertedRow.updated_at).toBe("string");
    expect(upsertedRow.updated_at.length).toBeGreaterThan(10);
  });

  it("rateLimit does not clear active buckets when exceeding 10,000 keys", () => {
    const t0 = 1_000_000;
    // Fill active bucket to limit=2
    expect(rateLimit("victim:ip", 2, 60_000, t0)).toBe(true);
    expect(rateLimit("victim:ip", 2, 60_000, t0 + 1)).toBe(true);
    expect(rateLimit("victim:ip", 2, 60_000, t0 + 2)).toBe(false);

    // Flood 10,050 other unique keys while touching victim once in the middle to keep it recent,
    // OR flood 10,050 keys and ensure active recent bucket is NOT wiped by buckets.clear()
    for (let i = 0; i < 5_000; i++) {
      rateLimit(`flood:${i}`, 5, 60_000, t0 + 10);
    }
    expect(rateLimit("victim:ip", 2, 60_000, t0 + 15)).toBe(false);
    for (let i = 5_000; i < 10_050; i++) {
      rateLimit(`flood:${i}`, 5, 60_000, t0 + 20);
    }
    expect(rateLimit("victim:ip", 2, 60_000, t0 + 25)).toBe(false);
  });

  it("waitlist and tester-application inserts supply non-null UUID id", async () => {
    const insertedRows: Array<Record<string, unknown>> = [];
    mockFrom.mockImplementation(() => ({
      select: () => ({
        eq: () => ({
          maybeSingle: async () => ({ data: null, error: null }),
        }),
      }),
      insert: async (rows: Array<Record<string, unknown>>) => {
        insertedRows.push(...rows);
        return { error: null };
      },
    }));

    const wlRes = await waitlistPost(
      new Request("http://localhost/api/waitlist", {
        method: "POST",
        headers: { "Content-Type": "application/json", "x-forwarded-for": "10.1.1.1" },
        body: JSON.stringify({ email: "rider1@example.com" }),
      })
    );
    expect(wlRes.status).toBe(200);

    const taRes = await testerPost(
      new Request("http://localhost/api/tester-application", {
        method: "POST",
        headers: { "Content-Type": "application/json", "x-forwarded-for": "10.1.1.2" },
        body: JSON.stringify({ name: "Rider One", email: "rider1@example.com" }),
      })
    );
    expect(taRes.status).toBe(200);

    expect(insertedRows.length).toBe(2);
    for (const row of insertedRows) {
      expect(typeof row.id).toBe("string");
      expect((row.id as string).length).toBeGreaterThan(20);
    }
  });
});

// Keep NextResponse imported for type compatibility
void NextResponse;
