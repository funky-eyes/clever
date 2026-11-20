export function versionedDeletePath(kind: 'gateways' | 'a2a' | 'servers', id: string, version: number): string {
  if (!id || !Number.isSafeInteger(version) || version < 0) throw new TypeError('Invalid delete version');
  return `/${kind}/${encodeURIComponent(id)}?expected_version=${version}`;
}
