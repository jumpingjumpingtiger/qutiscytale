/** Display marker only; stored names and wire invitations remain unchanged. */
export function formatPlazaName(name: string): string {
  return `#${name.trim().replace(/^#+\s*/, '') || 'Plaza'}`;
}
