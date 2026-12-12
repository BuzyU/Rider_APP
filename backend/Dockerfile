FROM node:20-slim
WORKDIR /app

# Copy package manifests + Prisma schema BEFORE npm ci so postinstall/prisma generate has schema.prisma
COPY package*.json ./
COPY prisma ./prisma/
RUN npm ci --omit=dev && npx prisma generate

COPY . .
RUN chown -R node:node /app

USER node
ENV NODE_ENV=production
ENV PORT=10000
EXPOSE 10000
CMD ["npm", "start"]
