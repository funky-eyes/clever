export type RootRecord = { uri: string; name: string | null };

export function readRoots(value: unknown): RootRecord[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid root list');
  return value.map(root => {
    if (!root || typeof root !== 'object' || typeof root.uri !== 'string'
      || (root.name !== null && typeof root.name !== 'string')) throw new TypeError('Invalid root record');
    return { uri: root.uri, name: root.name };
  });
}

/** Clever decodes the target, then removes one trailing slash before matching the wildcard. */
export function rootPath(uri: string): string {
  return '/roots/' + encodeURIComponent(uri) + '/';
}
