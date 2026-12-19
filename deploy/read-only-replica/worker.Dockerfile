FROM python:3.13-alpine
RUN apk add --no-cache postgresql17-client && pip install --no-cache-dir --only-binary=:all: 'paramiko==4.0.0' 'PyMySQL==1.1.2'
