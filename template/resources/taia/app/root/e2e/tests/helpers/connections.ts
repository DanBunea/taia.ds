import { Page, Request } from '@playwright/test';

/**
 * Counts a page's nds-connect connections, as the browser sees them: a
 * request is open from the moment it is sent until it finishes (the stream
 * ended) or fails (aborted). `opened()` is how many were ever sent.
 *
 * Why: a reconnect bug is invisible in the UI — every reconnect re-renders the
 * same state — so the only way to see a reconnect loop, or a stream nobody
 * closed, is to count the connections.
 */
export function trackConnections(page: Page, pattern = '/ds/nds-connect/') {
  const open = new Set<Request>();
  let opened = 0;
  page.on('request', (r) => {
    if (!r.url().includes(pattern)) return;
    opened += 1;
    open.add(r);
  });
  page.on('requestfinished', (r) => open.delete(r));
  page.on('requestfailed', (r) => open.delete(r));
  return { opened: () => opened, open: () => open.size };
}
