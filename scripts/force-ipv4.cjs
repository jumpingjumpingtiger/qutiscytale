/**
 * Preload for EAS/Expo CLI when IPv6 routes to api.expo.dev hang.
 * Usage: NODE_OPTIONS="--require ./scripts/force-ipv4.cjs --dns-result-order=ipv4first"
 */
const dns = require('dns');

try {
  dns.setDefaultResultOrder('ipv4first');
} catch {
  // older Node
}

const originalLookup = dns.lookup.bind(dns);

dns.lookup = function lookup(hostname, options, callback) {
  if (typeof options === 'function') {
    return originalLookup(hostname, { family: 4, hints: 0 }, options);
  }
  if (typeof options === 'number') {
    return originalLookup(hostname, { family: 4, hints: 0 }, callback);
  }
  const opts = { ...(options || {}), family: 4 };
  return originalLookup(hostname, opts, callback);
};
