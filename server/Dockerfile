# syntax=docker/dockerfile:1

FROM --platform=$BUILDPLATFORM golang:1.27-bookworm AS build
WORKDIR /src

ARG TARGETOS
ARG TARGETARCH
ARG VERSION=0.1.0-dev

COPY server/go.mod server/go.sum ./
RUN go mod download

COPY server/ .
RUN CGO_ENABLED=0 GOOS=${TARGETOS} GOARCH=${TARGETARCH} \
    go build -trimpath -ldflags="-s -w -X main.version=${VERSION}" -o /out/quay ./cmd/quay

FROM debian:bookworm-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        ffmpeg \
        tesseract-ocr \
        tesseract-ocr-deu \
        tesseract-ocr-eng \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --home-dir /nonexistent --shell /usr/sbin/nologin quay

COPY --from=build /out/quay /usr/local/bin/quay
COPY sync/sync-config.yaml /usr/share/quay/sync-config.yaml

USER 10001:10001
EXPOSE 8080

ENTRYPOINT ["/usr/local/bin/quay"]
CMD ["server"]
