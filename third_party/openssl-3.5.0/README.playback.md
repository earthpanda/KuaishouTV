# OpenSSL ARMv8 AES object

These files are from the `openssl-3.5.0` upstream tag, Apache-2.0 licensed;
`LICENSE.txt` is retained here. `aesv8-armx-linux32.S` is generated from
`crypto/aes/asm/aesv8-armx.pl` using `perl .../aesv8-armx.pl linux32
.../aesv8-armx-linux32.S` and the adjacent upstream translator. It is checked
in so Android builds do not require Perl. The source and generated output are
retained together for review and regeneration.

Only the official GStreamer 1.28.8 Android armv7 `libcrypto.a` with SHA-256
`1cbcc42be5193ad7d093cf3c0726d70cb6b6ec2960d64ba53f4baed46b7b9784`
is accepted for this replacement. Other archives require a fresh analysis;
the build fails closed rather than mixing unreviewed OpenSSL objects.
