// RFC 9421 HTTP message signatures in DIFME's Web Bot Auth profile (services/scheme-sim/internal/webbotauth): Ed25519, the
// key named by its RFC 7638 thumbprint, 60 s, a fresh nonce. The private key stays in the security module.
import crypto from 'node:crypto';

const sha256 = b => crypto.createHash('sha256').update(b).digest();

/** The headers that sign one request. `key`: { kid, sign(Buffer) -> Promise<Buffer> }. */
export async function signatureHeaders(key, method, url, body, now = Date.now()) {
  const u = new URL(url), created = Math.floor(now / 1000), out = {};
  const parts = [['@method', method.toUpperCase()], ['@scheme', u.protocol.slice(0, -1)], ['@authority', u.host.toLowerCase()],
    ['@path', u.pathname], ['@query', '?' + u.search.replace(/^\?/, '')]];
  if (body?.length) {
    out['content-digest'] = `sha-256=:${sha256(body).toString('base64')}:`;
    parts.push(['content-digest', out['content-digest']]);
  }
  const params = `(${parts.map(([n]) => `"${n}"`).join(' ')});created=${created};expires=${created + 60};keyid="${key.kid}";alg="ed25519";`
    + `nonce="${crypto.randomBytes(16).toString('base64url')}";tag="agent-browser-auth"`;
  const base = parts.map(([n, v]) => `"${n}": ${v}\n`).join('') + `"@signature-params": ${params}`;
  out['signature-input'] = `sig1=${params}`;
  out.signature = `sig1=:${(await key.sign(Buffer.from(base))).toString('base64')}:`;
  return out;
}

export const thumbprint = x => sha256(`{"crv":"Ed25519","kty":"OKP","x":"${x}"}`).toString('base64url');

/** The agent's web key in the security module at `url`, under `label`. */
export async function moduleKey(url, label) {
  const ask = async (path, init) => {
    const r = await fetch(url + path, { ...init, signal: AbortSignal.timeout(5_000) });
    if (!r.ok) throw new Error(`security module: HTTP ${r.status}`);
    return r.json();
  };
  const { x5c } = await ask(`/v1/certs/${label}`);
  const { x } = new crypto.X509Certificate(Buffer.from(x5c, 'base64')).publicKey.export({ format: 'jwk' });
  return {
    kid: thumbprint(x),
    sign: async data => Buffer.from((await ask('/v1/sign/ed25519', { method: 'POST', headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ key: label, data: data.toString('hex') }) })).signature, 'hex'),
  };
}
