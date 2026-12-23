import type { ReactNode } from 'react';
import { connection } from 'next/server';

export const metadata = { title: 'DBForensics' };

// Rendered per request so proxy.ts can give every page view its own CSP nonce.
export default async function RootLayout({ children }: { children: ReactNode }) {
  await connection();
  return (
    <html lang="en">
      <body style={{ fontFamily: 'system-ui, sans-serif', maxWidth: 760, margin: '2rem auto', padding: '0 1rem' }}>
        {children}
      </body>
    </html>
  );
}
