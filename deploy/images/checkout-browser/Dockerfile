# The agent's browser (ADR-042, decision 16, route 2): services/checkout-browser with Debian's Chromium (BSD-3-Clause) and
# playwright-core (Apache-2.0), which drives it and brings no browser of its own. Context: the repository root.
#   docker build -f deploy/images/checkout-browser/Dockerfile -t difme-checkout-browser .
FROM node:22-trixie-slim AS deps
WORKDIR /app
COPY services/checkout-browser/package.json services/checkout-browser/package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund

FROM node:22-trixie-slim
RUN apt-get update && apt-get install -y --no-install-recommends chromium-headless-shell ca-certificates \
 && rm -rf /var/lib/apt/lists/* /usr/local/lib/node_modules /usr/local/bin/npm /usr/local/bin/npx /opt/yarn*
WORKDIR /app
COPY --from=deps /app/node_modules node_modules
COPY services/checkout-browser/*.mjs services/checkout-browser/package.json ./
ENV CHROMIUM=/usr/bin/chromium-headless-shell HOME=/tmp
USER 65532:65532
EXPOSE 8098
CMD ["node", "server.mjs"]
