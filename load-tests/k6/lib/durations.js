// Converts k6 duration strings such as "90s", "2m", "1h30m" or "500ms" to seconds.
export function parseDuration(text) {
    const pattern = /(\d+(?:\.\d+)?)(ms|s|m|h)/g;
    const factors = { ms: 0.001, s: 1, m: 60, h: 3600 };
    let seconds = 0;
    let matched = '';
    let part;
    while ((part = pattern.exec(text)) !== null) {
        seconds += parseFloat(part[1]) * factors[part[2]];
        matched += part[0];
    }
    if (matched !== text) throw new Error(`invalid duration: ${text}`);
    return seconds;
}
