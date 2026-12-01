# The Angular UI, built once and served by nginx, which also proxies /api to the server. Build context: repository root.
FROM node:22-slim AS build
WORKDIR /app
ENV NG_CLI_ANALYTICS=false
COPY angular/package.json angular/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY angular/ ./
RUN npx ng build

FROM nginx:1.29-alpine
COPY docker/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist/angular/browser /usr/share/nginx/html
EXPOSE 80
