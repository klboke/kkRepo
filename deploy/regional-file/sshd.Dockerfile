FROM alpine:3.22
RUN apk add --no-cache openssh-server openssh-sftp-server && adduser -D -h / -s /bin/false mirror && passwd -d mirror
ENTRYPOINT ["/usr/sbin/sshd","-De","-f","/etc/ro_sshd_config"]
