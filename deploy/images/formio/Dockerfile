# formio API server built from the vendored, pinned source (ADR-008). Context: vendor/formio/server.
# Open source only (2026-11-20, owner decision "shim it out"):
#   - package.json declares the runtime deps upstream's source requires (@formio/vm OSL-3.0, @formio/nextgen ISC);
#   - @formio/feature-flags (proprietary subscription licence upstream) resolves to our MIT stand-in in shims/;
#   - ckeditor5 (GPL-2.0-or-later with an attribution badge, or commercial) resolves to an MIT stand-in in shims/ that
#     refuses to load (owner 2026-12-13: no licence issues of any kind). Rich-text fields use Quill (BSD-3-Clause);
#     the renderer patch vendor/patches/formio-js/0001 opens any CKEditor field in Quill. @formio/nextgen also ships
#     a prebuilt CKEditor chunk for its browser embed: it is deleted below, and the build fails if any CKEditor code remains.
# package-lock.json pins the whole tree; the Syft SBOM attached to the image records it.
# isolated-vm (via @formio/vm) compiles natively here; the full bookworm image has python3/make/g++.
FROM node:22-bookworm AS build
WORKDIR /app
COPY package.json package-lock.json ./
COPY shims/ ./shims/
# Full install first: 4.11 needs `npm run build` (webpack, a dev dependency) to generate src/vm/bundles/*.js, the
# sandbox bundles the server reads at startup. Without them it died with ENOENT on core-lodash-moment-inputmask.js
# (cluster-verify 2026-11-20). Dev dependencies are pruned before the runtime stage.
RUN npm ci --no-audit --no-fund
COPY src/ ./src/
COPY config/ ./config/
COPY *.js *.txt default-template.json ./
RUN npm run build && test -s src/vm/bundles/core-lodash-moment-inputmask.js && npm prune --omit=dev --no-audit --no-fund
RUN rm -f node_modules/@formio/nextgen/dist/embed/chunks/ckeditor5-* \
 && test ! -e node_modules/@ckeditor \
 && test "$(readlink node_modules/ckeditor5)" = "../shims/ckeditor5" \
 && ! find node_modules -name 'ckeditor5*' -not -path node_modules/ckeditor5 | grep .

FROM node:22-bookworm-slim
ENV NODE_ENV=production PORT=3001
# npm is not needed at runtime; its bundled packages (e.g. cross-spawn) only add scanner findings
RUN rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack /usr/local/bin/npm /usr/local/bin/npx \
    /usr/local/bin/corepack /opt/yarn* /usr/local/bin/yarn*
WORKDIR /app
COPY --from=build --chown=1000:1000 /app /app
USER 1000
EXPOSE 3001
CMD ["node", "--max-old-space-size=384", "main"]
