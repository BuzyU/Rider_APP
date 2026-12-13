import type { Metadata } from "next";
import "./globals.css";

export const metadata: Metadata = {
  title: "RiderVoice — Tactical Motorcycle Intercom & Group Comms",
  description: "Hands-free tactical voice intercom for motorcycle squads. Low latency, no proprietary hardware locks, and universal Bluetooth helmet connectivity.",
};

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="en">
      <body>{children}</body>
    </html>
  );
}
