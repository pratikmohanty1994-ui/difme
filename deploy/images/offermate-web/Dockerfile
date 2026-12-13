# The OfferMate web build (ADR-042): the same Vue app as the native one, on the fetch transport, behind the edge's OIDC
# session at offermate.difme.local. Only the OfferMate page and its assets are shipped; the edge sets the CSP (with
# Trusted Types), HSTS and the other headers. Context: the repository root (the typecheck reads verticals/).
#   docker build -f deploy/images/offermate-web/Dockerfile -t difme-offermate-web .
FROM node:22-bookworm AS build
WORKDIR /src/edge/app
COPY edge/app/package.json edge/app/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY verticals/ /src/verticals/
COPY edge/app/ ./
RUN npm run -s typecheck && DIFME_PAGE=offermate VITE_OFFERMATE=web npx vite build && test -f dist/offermate.html

FROM nginxinc/nginx-unprivileged:1.31.7-alpine
USER root
RUN apk upgrade --no-cache
USER 101
COPY --from=build /src/edge/app/dist/ /usr/share/nginx/html/
COPY deploy/images/offermate-web/nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 8080
