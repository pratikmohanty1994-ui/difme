# The offer feed (ADR-045): the app's reader of the banks' public offer pages (edge/app/src/offermate/offers.ts) as a small
# service for offermate-svc. One bundled file, no dependencies at run time. Context: the repository root.
#   docker build -f deploy/images/offer-feed/Dockerfile -t difme-offer-feed .
FROM node:22-bookworm AS build
WORKDIR /src/edge/app
COPY edge/app/package.json edge/app/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY edge/app/scripts/offer-feed.mjs edge/app/scripts/sample-sources.ts edge/app/scripts/store-feeds.ts scripts/
COPY edge/app/src/offermate/ src/offermate/
RUN npx esbuild scripts/offer-feed.mjs --bundle --platform=node --target=node22 --format=esm --outfile=/out/offer-feed.mjs

FROM gcr.io/distroless/nodejs22-debian13:nonroot
COPY --from=build /out/offer-feed.mjs /app/offer-feed.mjs
EXPOSE 8096
CMD ["/app/offer-feed.mjs"]
