FROM postgres:17-alpine@sha256:84962f84a57fd2e6333de040999ad81cb6497e10bbf428579955fec06c5db325
# Never start as root. The root-only user-switching helper is unnecessary here.
RUN apk upgrade --no-cache && rm /usr/local/bin/gosu
USER 70:70
