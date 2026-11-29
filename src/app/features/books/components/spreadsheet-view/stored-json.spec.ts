import { formatStoredJson } from './stored-json';

describe('Stored JSON presentation', () => {
  it('indents the API tokens without rounding large integers or changing value types', () => {
    const source =
      '{"fileId":9223372036854775807,"rows":[{"number":1.2300e+4,"text":"0012","empty":null,"active":true,"other":false}]}';
    const formatted = formatStoredJson(source);
    expect(formatted.text).toContain('"fileId": 9223372036854775807');
    expect(formatted.text).toContain('"number": 1.2300e+4');
    expect(formatted.text).toContain('"text": "0012"');
    expect(formatted.text).toContain('"empty": null');
    expect(formatted.text).toContain('\n  "rows": [\n    {');
    expect(JSON.parse(formatted.text)).toEqual(JSON.parse(source));
    expect(formatted.empty).toBe(false);
  });

  it('preserves quoted whitespace, braces, escaped quotes and nested empty values', () => {
    const value = { title: 'a \\" , { [ : } ]  b\nnext', nested: [{}, [], ''], unicode: '\u1234' };
    const result = formatStoredJson(JSON.stringify(value));
    expect(JSON.parse(result.text)).toEqual(value);
    expect(result.text).toContain('{}');
    expect(result.text).toContain('[]');
  });

  it.each([
    '',
    'null',
    '[]',
    '{}',
    '{"header":{"column_1":"Name"},"rows":[]}',
    '{"sheets":[]}',
    '{"sheets":[{"rows":[]},{"rows":[]}]}',
  ])('recognizes an empty stored response while retaining its JSON: %s', (source) => {
    const result = formatStoredJson(source);
    expect(result.empty).toBe(true);
    if (source) expect(JSON.parse(result.text)).toEqual(JSON.parse(source));
  });

  it('rejects malformed JSON instead of presenting an HTML page as spreadsheet data', () => {
    expect(() => formatStoredJson('<html>unavailable</html>')).toThrow('valid JSON');
  });

  it('supports an empty response body and a large string cell without changing either value', () => {
    expect(formatStoredJson(null)).toEqual({ text: '', empty: true });
    const value = { rows: [{ payload: { column_1: 'x'.repeat(500_000) } }] };
    const formatted = formatStoredJson(JSON.stringify(value));
    expect(JSON.parse(formatted.text)).toEqual(value);
  });
});
