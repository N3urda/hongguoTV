FROM rust:1.97-bookworm AS build
WORKDIR /source
COPY rust-provider/ rust-provider/
COPY rust-core/ rust-core/
COPY rust-desktop/ rust-desktop/
COPY assets/brand/logo-pixel.png assets/brand/logo-pixel.png
COPY kotlin-tv/app/src/main/res/drawable-nodpi/brand_mark.png kotlin-tv/app/src/main/res/drawable-nodpi/brand_mark.png
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/source/rust-desktop/target \
    cargo build --manifest-path rust-desktop/Cargo.toml --no-default-features --release --locked \
    && cp rust-desktop/target/release/hongguo-desktop /usr/local/bin/hongguo-monitor

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /data && chown 65532:65532 /data
COPY --from=build /usr/local/bin/hongguo-monitor /usr/local/bin/hongguo-monitor
USER 65532:65532
ENV HONGGUO_MONITOR_DATA_DIR=/data HONGGUO_RUST_DATA_DIR=/data HONGGUO_MONITOR_BIND=0.0.0.0:9173
EXPOSE 9173
VOLUME ["/data"]
STOPSIGNAL SIGTERM
ENTRYPOINT ["/usr/local/bin/hongguo-monitor", "--monitor"]
