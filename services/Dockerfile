# syntax=docker/dockerfile:1.7
FROM golang:1.25-alpine AS builder

WORKDIR /src
RUN apk add --no-cache ca-certificates tzdata

COPY go.mod go.sum ./
RUN go mod download

COPY . .
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/recap-api ./cmd/api \
 && CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/recap-worker ./cmd/worker

FROM alpine:3.21 AS runtime
RUN apk add --no-cache ca-certificates tzdata \
 && addgroup -S -g 10001 recap \
 && adduser -S -u 10001 -G recap recap

WORKDIR /app
COPY --from=builder /out/recap-api /usr/local/bin/recap-api
COPY --from=builder /out/recap-worker /usr/local/bin/recap-worker

USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/recap-api"]
