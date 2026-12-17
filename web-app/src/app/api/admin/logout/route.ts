import { cookies } from "next/headers";
import { NextResponse } from "next/server";
import { adminAuth } from "@/utils/firebase/admin";

export async function POST() {
  const cookieStore = await cookies();
  const sessionCookie = cookieStore.get("__session")?.value;

  if (sessionCookie) {
    try {
      const decoded = await adminAuth().verifySessionCookie(sessionCookie);
      if (decoded?.uid) {
        await adminAuth().revokeRefreshTokens(decoded.uid);
      }
    } catch (err) {
      console.warn("[admin logout] token revocation skipped:", err);
    }
  }

  const cookieOpts = {
    httpOnly: true,
    secure: process.env.NODE_ENV === "production",
    sameSite: "lax" as const,
    path: "/",
    maxAge: 0,
  };

  cookieStore.set("__session", "", cookieOpts);
  cookieStore.set("rv_admin", "", cookieOpts);

  return NextResponse.json({ ok: true });
}
