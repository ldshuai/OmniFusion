FROM node:24-alpine AS builder
WORKDIR /src
COPY package*.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund --replace-registry-host=always --registry=https://registry.npmjs.org/
COPY . .
RUN npm run build
FROM nginx:latest
COPY --from=builder /src/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf
