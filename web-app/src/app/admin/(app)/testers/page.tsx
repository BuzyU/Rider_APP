import Link from "next/link";
import { requireAdminPage } from "@/lib/auth/requireAdminPage";
import { supabaseAdmin } from "@/utils/supabase/admin";
import TestersTable, { TesterApplicationRow } from "./TestersTable";

export const dynamic = "force-dynamic";

const PAGE_SIZE = 50;

export default async function AdminTestersPage({
  searchParams,
}: {
  searchParams?: Promise<{ page?: string }>;
}) {
  await requireAdminPage();
  const resolvedParams = searchParams ? await searchParams : {};
  const page = Math.max(1, parseInt(resolvedParams.page ?? "1", 10) || 1);
  const from = (page - 1) * PAGE_SIZE;
  const to = from + PAGE_SIZE - 1;

  let applications: TesterApplicationRow[] = [];
  let totalCount = 0;
  let tableMissing = false;

  try {
    const { data, count, error } = await supabaseAdmin
      .from("tester_applications")
      .select(
        "id, name, email, phone, device_model, motorcycle_model, experience_notes, apk_version, status, download_count, created_at",
        { count: "exact" }
      )
      .order("created_at", { ascending: false })
      .range(from, to);

    if (error) {
      if (error.code === "42P01") {
        tableMissing = true;
      }
    } else if (data) {
      applications = data as TesterApplicationRow[];
      totalCount = count ?? data.length;
    }
  } catch {
    tableMissing = true;
  }

  const hasNext = from + applications.length < totalCount;

  return (
    <section className="admin-card">
      <span className="admin-section-pill">Early Access</span>
      <h2>Tester Applications</h2>
      <p>
        Review rider applications, approve or reject tester access, and monitor APK test deployments.
      </p>

      {tableMissing && (
        <div
          style={{
            marginTop: "1.5rem",
            padding: "1rem 1.25rem",
            backgroundColor: "rgba(255, 85, 0, 0.08)",
            border: "1px solid rgba(255, 85, 0, 0.2)",
            borderRadius: "12px",
            color: "var(--text-primary)",
          }}
        >
          <strong>Note:</strong> The <code>tester_applications</code> table has not been created in Supabase yet.
          Run <code>backend/supabase_tester_applications.sql</code> in your Supabase SQL Editor to enable full database persistence.
        </div>
      )}

      <div style={{ marginTop: "1.5rem", overflowX: "auto" }}>
        <TestersTable initialApplications={applications} />
      </div>

      {(page > 1 || hasNext) && (
        <div style={{ marginTop: "16px", display: "flex", gap: "12px", alignItems: "center" }}>
          {page > 1 && (
            <Link href={`/admin/testers?page=${page - 1}`} className="admin-button">
              Previous
            </Link>
          )}
          <span className="admin-muted">Page {page}</span>
          {hasNext && (
            <Link href={`/admin/testers?page=${page + 1}`} className="admin-button">
              Next
            </Link>
          )}
        </div>
      )}
    </section>
  );
}
