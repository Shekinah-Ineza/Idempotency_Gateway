export const metadata = {
  title: "FinSafe Idempotency Gateway Demo",
  description: "A small Next.js client for testing the Java pay-once API.",
};

export default function RootLayout({ children }) {
  return (
    <html lang="en">
      <body>{children}</body>
    </html>
  );
}
