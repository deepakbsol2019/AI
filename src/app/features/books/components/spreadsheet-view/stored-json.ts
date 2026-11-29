export interface StoredJsonDisplay {
  text: string;
  empty: boolean;
}

/** Validate JSON, then indent its original tokens so large numbers and string cells stay exact. */
export function formatStoredJson(raw: string | null | undefined): StoredJsonDisplay {
  if (raw == null || !raw.trim()) return { text: '', empty: true };
  let value: unknown;
  try {
    value = JSON.parse(raw) as unknown;
  } catch {
    throw new Error('The service did not return valid JSON data. Please try again.');
  }
  const parts: string[] = [];
  let depth = 0;
  let quoted = false;
  let escaped = false;
  let previous = '';
  let start = 0;
  const line = () => parts.push('\n', '  '.repeat(depth));
  const token = (end: number) => {
    if (end > start) parts.push(raw.slice(start, end));
    start = end + 1;
  };
  for (let index = 0; index < raw.length; ++index) {
    const character = raw[index];
    if (quoted) {
      if (escaped) escaped = false;
      else if (character === '\\') escaped = true;
      else if (character === '"') quoted = false;
    } else if (character === '"') {
      quoted = true;
    } else if (/\s/.test(character)) {
      token(index);
      continue;
    } else if (character === '{' || character === '[') {
      token(index);
      parts.push(character);
      ++depth;
      let next = index + 1;
      while (/\s/.test(raw[next] || '') && next < raw.length) ++next;
      if (raw[next] !== (character === '{' ? '}' : ']')) line();
    } else if (character === '}' || character === ']') {
      token(index);
      --depth;
      if (previous !== (character === '}' ? '{' : '[')) line();
      parts.push(character);
    } else if (character === ',') {
      token(index);
      parts.push(character);
      line();
    } else if (character === ':') {
      token(index);
      parts.push(': ');
    }
    previous = character;
  }
  token(raw.length);
  return { text: parts.join(''), empty: isEmpty(value) };
}

function isEmpty(value: unknown): boolean {
  if (value === null || value === '') return true;
  if (Array.isArray(value)) return value.length === 0;
  if (typeof value !== 'object') return false;
  const record = value as Record<string, unknown>;
  if (!Object.keys(record).length) return true;
  if (Array.isArray(record['rows'])) return record['rows'].length === 0;
  if (Array.isArray(record['sheets']))
    return record['sheets'].every((sheet: unknown) => isEmpty(sheet));
  return false;
}
