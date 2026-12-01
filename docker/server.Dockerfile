# The TypeScript HTTP server (recipes API for the UI). Build context: repository root.
FROM node:22-slim
WORKDIR /app/typescript
COPY typescript/package.json typescript/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY typescript/ ./
COPY recipes/ /app/recipes/
ENV COOKBOOK_RECIPES_DIR=/app/recipes \
    PORT=3000
EXPOSE 3000
USER node
CMD ["npx", "tsx", "src/server.ts"]
