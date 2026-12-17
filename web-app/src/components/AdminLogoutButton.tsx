"use client";

import { useState } from "react";
import { useRouter } from "next/navigation";

export default function AdminLogoutButton() {
  const router = useRouter();
  const [signingOut, setSigningOut] = useState(false);

  const handleLogout = async () => {
    setSigningOut(true);
    try {
      await fetch("/api/admin/logout", { method: "POST" });
    } finally {
      router.replace("/admin/login");
      router.refresh();
    }
  };

  return (
    <button
      className="admin-button admin-button--ghost"
      type="button"
      disabled={signingOut}
      onClick={handleLogout}
    >
      {signingOut ? "Signing out..." : "Logout"}
    </button>
  );
}
