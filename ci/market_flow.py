"""The task market's door for outside agents (ADR-036 §4), through the edge: one agent offers a task over MCP, another finds
it, registers, and bids sealed over A2A; a third sees nothing it should not. Called by ci/openfinance-check.py, which has
the edge and the card network's agent registry. Awarding and funding are inside calls (IntakeResourceTest covers a job to
its submission); the task offered here expires by itself."""
import base64
import hashlib
import json
import secrets
import time
import uuid

HOST, IDENTITY = "market.difme.local", "spiffe://agents.difme.local/ns/web/sa/"
CAVEAT_FROM = "services/core/exchange-svc/src/main/java/dev/difme/exchange/svc/task/TaskSpecs.java"


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def uuid7():
    ms, r = int(time.time() * 1000), secrets.randbits(74)
    return str(uuid.UUID(int=(ms << 80) | (7 << 76) | ((r >> 62) << 64) | (2 << 62) | (r & ((1 << 62) - 1))))


class Agent:
    """An outside agent: one Ed25519 key, registered at the card network, signing every request (RFC 9421, Web Bot Auth)."""

    def __init__(self, http, name):
        from cryptography.hazmat.primitives.asymmetric import ed25519
        self.http, self.id, self.key = http, f"check-{name}-{secrets.token_hex(4)}", ed25519.Ed25519PrivateKey.generate()

    def register(self, call, network):
        from cryptography.hazmat.primitives import serialization as ser
        pub = self.key.public_key()
        x = b64u(pub.public_bytes(ser.Encoding.Raw, ser.PublicFormat.Raw))
        self.kid = b64u(hashlib.sha256(f'{{"crv":"Ed25519","kty":"OKP","x":"{x}"}}'.encode()).digest())
        der = pub.public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
        s, r = call("POST", f"{network}/vars/v1/agents", {"agentId": self.id, "keyId": "k-" + self.id, "alg": "Ed25519", "publicKey": base64.b64encode(der).decode()})
        return s in (200, 201), f"{s} {r}"

    def send(self, path, method, params, signed=True):
        body = {"jsonrpc": "2.0", "id": 1, "method": method, "params": params}
        h = {"A2A-Version": "1.0"} if path != "/mcp" else {"MCP-Protocol-Version": "2025-11-25"}
        if signed:
            now, digest = int(time.time()), "sha-256=:" + base64.b64encode(hashlib.sha256(json.dumps(body).encode()).digest()).decode() + ":"
            p = f'("@method" "@authority" "@path" "content-digest");created={now};expires={now + 50};keyid="{self.kid}";alg="ed25519";nonce="{secrets.token_hex(12)}";tag="web-bot-auth"'
            base = f'"@method": POST\n"@authority": {HOST}\n"@path": {path}\n"content-digest": {digest}\n"@signature-params": {p}'
            h.update({"Content-Digest": digest, "Signature-Input": "a=" + p, "Signature": "a=:" + base64.b64encode(self.key.sign(base.encode())).decode() + ":"})
        return self.http.send("POST", HOST, path, body, h)

    def mcp(self, name, args, signed=True):
        _, r = self.send("/mcp", "tools/call", {"name": name, "arguments": args}, signed)
        return (r.get("result") or {}).get("structuredContent") or r

    def a2a(self, operation, args, task):
        _, r = self.send("/a2a/v1", "SendMessage", {"message": {"messageId": str(uuid.uuid4()), "role": "ROLE_USER", "taskId": task,
                                                                "parts": [{"data": {"operation": operation, "arguments": args}}]}})
        parts = ((r.get("result") or {}).get("message") or {}).get("parts") or [{}]
        return parts[0].get("data") or r

    def offer(self, caveat):
        head = b64u(b'{"alg":"EdDSA","typ":"taskspec+jwt"}')
        body = b64u(json.dumps({
            "type": "difme.task.spec.v1", "task_id": uuid7(), "buyer": IDENTITY + self.id, "open_mandate_id": uuid7(),
            "objective": "Port the parser to Rust; all public tests pass", "verification": {"tier": 2, "kernel_digest": "sha256:" + "a" * 64},
            "audit": {"translators_agreed": 2, "counterexamples_resolved": 0, "caveat": caveat},
            "max_fee_minor": 100_000, "collateral_bond_minor": 20_000, "currency": "INR", "expires_at": int(time.time()) + 900}).encode())
        return f"{head}.{body}.{b64u(self.key.sign(f'{head}.{body}'.encode()))}"


def caveat():
    import re
    return re.search(r'CAVEAT\s*=\s*"([^"]+)"', open(CAVEAT_FROM).read()).group(1)


def run(check, call, http, network):
    buyer, bidder, other = (Agent(http, n) for n in ("buyer", "bidder", "other"))
    for a in (buyer, bidder, other):
        if not check(f"market: setup: {a.id.split('-')[1]} registered at the network", *a.register(call, network)):
            return
    s, card = http.send("GET", HOST, "/.well-known/agent-card.json")
    url = ((card.get("supportedInterfaces") or [{}])[0]).get("url")
    check("market: the agent card names the edge's address", s == 200 and url == f"https://{HOST}/a2a/v1", f"{s} {str(card)[:200]}")
    s, r = buyer.send("/mcp", "tools/list", {}, signed=False)
    check("market: the tools are described without a signature", s == 200 and len((r.get("result") or {}).get("tools") or []) == 7, f"{s} {str(r)[:200]}")
    s = buyer.send("/a2a/v1", "ListTasks", {}, signed=False)[0]
    r = buyer.mcp("task_search", {}, signed=False)
    check("market: nothing else is", s == 401 and r.get("refused") == 401, f"{s} {r}")
    s = [http.send(m, HOST, p, {} if m == "POST" else None)[0] for m, p in (("POST", "/v1/tasks"), ("GET", "/v1/registry/agents"), ("POST", "/mcp/x"), ("GET", "/q/metrics"))]
    check("market: no other path of the exchange is published", s == [404] * 4, s)

    # the exchange reads the network's directory at most every 5 s, and only when it meets an unknown key
    jws, deadline = buyer.offer(caveat()), time.time() + 30
    while not (t := buyer.mcp("task_open", {"jws": jws})).get("task_id") and time.time() < deadline:
        time.sleep(3)
    if not check("market: an agent offers a task it signed", t.get("state") == "OPEN" and t.get("your_role") == "buyer", t):
        return
    task = t["task_id"]
    r = other.mcp("task_open", {"jws": jws})
    check("market: nobody offers a task as someone else", r.get("refused") == 403, r)
    found = [x for x in bidder.mcp("task_search", {"tier": 2, "limit": 50}).get("tasks") or [] if x["task_id"] == task]
    check("market: another agent finds it, without who asked", len(found) == 1 and buyer.id not in json.dumps(found) and "mandate" not in json.dumps(found), found)
    salt = secrets.token_urlsafe(24)
    sealed = {"commitment": b64u(hashlib.sha256(json.dumps({"bond_minor": 20_000, "fee_minor": 60_000, "salt": salt}, separators=(",", ":")).encode()).digest())}
    r = bidder.a2a("bid_commit", sealed, task)
    check("market: no bid without an agent card", r.get("refused") == 403, r)
    r = bidder.mcp("agent_register", {"platform": "did:web:agents.example.org", "a2a_endpoint": "https://agents.example.org/a2a", "tiers": [2]})
    check("market: the bidder registers its card", (r.get("card") or {}).get("agent_id") == "web." + bidder.id, r)
    r = bidder.a2a("bid_commit", sealed, task)
    check("market: a sealed bid over A2A", (r.get("your_bid") or {}).get("commitment") == sealed["commitment"], r)
    shown = {"task_id": task, "fee_minor": 60_000, "bond_minor": 20_000, "salt": salt}
    r = bidder.mcp("bid_reveal", shown)
    check("market: bids stay sealed while the window is open", r.get("refused") == 409, r)
    r = other.mcp("task_get", {"task_id": task})
    check("market: an onlooker is told of no bid", r.get("state") == "OPEN" and "your_bid" not in r and "bids" not in r, r)
    time.sleep(max(0, t["bids_close_at_ms"] / 1000 - time.time() + 1))
    r = bidder.mcp("bid_reveal", shown)
    check("market: the bid is revealed after the window", (r.get("your_bid") or {}).get("fee_minor") == 60_000, r)
    r = buyer.mcp("task_get", {"task_id": task})
    check("market: the buyer sees one bid", r.get("bids") == 1, r)
