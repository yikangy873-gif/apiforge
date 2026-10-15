# Build the existing agy-owned Vue console without changing its source.
FROM node:22-alpine AS build
WORKDIR /build
COPY agent-console/package.json agent-console/package-lock.json ./
RUN npm ci
COPY agent-console/ ./
RUN npm run build

FROM nginx:stable-alpine
COPY deploy/agent-service/nginx.conf /etc/nginx/nginx.conf
COPY --from=build /build/dist /usr/share/nginx/html
USER nginx
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8080/ || exit 1
ENTRYPOINT ["nginx", "-g", "daemon off;"]
