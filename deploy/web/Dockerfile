FROM node:22-alpine AS build
WORKDIR /build
COPY kb-web/package.json kb-web/package-lock.json ./
RUN npm ci
COPY kb-web/index.html kb-web/vite.config.js ./
COPY kb-web/src ./src
RUN npm run build

FROM nginx:1.28-alpine
COPY deploy/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /build/dist /usr/share/nginx/html
EXPOSE 8080
