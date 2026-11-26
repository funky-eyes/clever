/** Consume a link token before React mounts, so later navigation does not retain it in history. */
export function consumeResetToken(location: Pick<Location, 'pathname'>, history: Pick<History, 'replaceState'>): string | null {
  const match = /^\/console\/reset-password\/([A-Za-z0-9_-]{43})\/?$/.exec(location.pathname);
  if (!match) return null;
  history.replaceState(null, '', '/console/');
  return match[1];
}
