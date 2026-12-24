FROM node:22-alpine
ENV NODE_ENV=production
WORKDIR /app
COPY package*.json ./
RUN npm install --omit=dev
COPY web ./web
EXPOSE 3000
CMD ["npm","start"]
