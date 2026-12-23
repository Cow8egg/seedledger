# Adds a Python program to the worker image. Copy this file for your own workload.
ARG WORKER=seedledger
FROM ${WORKER}
USER root
RUN apk add --no-cache python3
WORKDIR /work
COPY --chmod=0444 ab_power.py ./
USER 10001:10001
