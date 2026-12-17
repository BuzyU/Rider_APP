import Link from "next/link";
import { requireAdminPage } from "@/lib/auth/requireAdminPage";
import UsersTable from "./UsersTable";
import { supabaseAdmin } from "@/utils/supabase/admin";

export const dynamic = "force-dynamic";

const PAGE_SIZE = 50;

export default async function AdminUsersPage({
  searchParams,
}: {
  searchParams?: Promise<{ page?: string }>;
}) {
  await requireAdminPage();
  const resolvedParams = searchParams ? await searchParams : {};
  const page = Math.max(1, parseInt(resolvedParams.page ?? "1", 10) || 1);
  const from = (page - 1) * PAGE_SIZE;
  const to = from + PAGE_SIZE - 1;

  const { data: users, count } = await supabaseAdmin
    .from("User")
    .select("id, email, handle, displayName, role, createdAt", { count: "exact" })
    .order("createdAt", { ascending: false })
    .range(from, to);

  const totalCount = count ?? 0;
  const hasNext = from + (users?.length ?? 0) < totalCount;

  return (
    <section className="admin-card">
      <span className="admin-section-pill">People</span>
      <h2>All users</h2>
      <p>Switch roles instantly to move riders between Customer and Admin.</p>
      <div style={{ marginTop: "20px" }}>
        <UsersTable initialUsers={users ?? []} />
      </div>
      {(page > 1 || hasNext) && (
        <div style={{ marginTop: "16px", display: "flex", gap: "12px", alignItems: "center" }}>
          {page > 1 && (
            <Link href={`/admin/users?page=${page - 1}`} className="admin-button">
              Previous
            </Link>
          )}
          <span className="admin-muted">Page {page}</span>
          {hasNext && (
            <Link href={`/admin/users?page=${page + 1}`} className="admin-button">
              Next
            </Link>
          )}
        </div>
      )}
    </section>
  );
}
