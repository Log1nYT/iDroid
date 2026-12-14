// SPDX-License-Identifier: GPL-3.0-or-later

// Daily SMS's link to the Android app: a stream socket the app listens on inside the root
// (SmsLink.java), which a guest reaches by its path like any local socket, as the calls' link
// does. One line a message, fields split by tabs; a tab, a new line and a backslash inside a
// field are written \t, \n and \\. Requests: "threads", "messages <thread>", "send <address>
// <text>", "watch". Answers: lines of "t <thread> <address> <name> <ms> <snippet>" or
// "m <id> <1 in|2 out> <ms> <text>" then "end"; "ok" or "err <why>"; "new <thread> <address>
// <name> <text>" for each message that arrives, on a watching connection.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef long ssize_t;
extern int socket(int, int, int);
extern int connect(int, const void*, unsigned);
extern int setsockopt(int, int, int, const void*, unsigned);
extern ssize_t read(int, void*, size_t);
extern ssize_t write(int, const void*, size_t);
extern int close(int);
extern unsigned sleep(unsigned);
extern size_t strlen(const char*);
extern int snprintf(char*, size_t, const char*, ...);
extern void* malloc(size_t);
extern void* realloc(void*, size_t);
extern void free(void*);
extern void* memmove(void*, const void*, size_t);
extern void* memchr(const void*, int, size_t);
#define AF_UNIX 1
#define SOCK_STREAM 1
#define SOL_SOCKET 0xffff
#define SO_NOSIGPIPE 0x1022
struct sockaddr_un {
  uint8_t sun_len;
  uint8_t sun_family;
  char sun_path[104];
};

#define SMS_SOCKET "/private/var/idroid/sms.sock"

static inline int sms_connect(void) {
  struct sockaddr_un a = {sizeof a, AF_UNIX, SMS_SOCKET};
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  if (fd < 0) return -1;
  int on = 1;
  setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
  if (connect(fd, (struct sockaddr*)&a, sizeof a) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

static inline bool sms_send_all(int fd, const char* s, size_t n) {
  while (n) {
    ssize_t w = write(fd, s, n);
    if (w <= 0) return false;
    s += w;
    n -= (size_t)w;
  }
  return true;
}

// A field escaped as the link writes it, into a new buffer (free it).
static inline char* sms_escape(const char* s) {
  size_t n = strlen(s), o = 0;
  char* out = malloc(n * 2 + 1);
  if (!out) return 0;
  for (size_t i = 0; i < n; i++) {
    char c = s[i];
    if (c == '\\' || c == '\t' || c == '\n') {
      out[o++] = '\\';
      out[o++] = c == '\t' ? 't' : c == '\n' ? 'n' : '\\';
    } else if (c != '\r') {
      out[o++] = c;
    }
  }
  out[o] = 0;
  return out;
}

// Unescapes a field in place.
static inline void sms_unescape(char* s) {
  char* o = s;
  for (; *s; s++) {
    if (*s == '\\' && s[1]) {
      s++;
      *o++ = *s == 't' ? '\t' : *s == 'n' ? '\n' : *s;
    } else {
      *o++ = *s;
    }
  }
  *o = 0;
}

// Splits a line at its tabs, in place: up to max fields, unescaped. Returns how many.
static inline int sms_fields(char* line, char** f, int max) {
  int n = 0;
  f[n++] = line;
  for (char* p = line; *p && n < max; p++) {
    if (*p == '\t') {
      *p = 0;
      f[n++] = p + 1;
    }
  }
  for (int i = 0; i < n; i++) sms_unescape(f[i]);
  return n;
}

// Lines from a connection: sms_line returns the next one (without its new line, valid until
// the next call), or 0 when the connection has ended.
struct sms_reader {
  int fd;
  char* buf;
  size_t len, cap, skip;
};

static inline char* sms_line(struct sms_reader* r) {
  if (r->skip) {
    memmove(r->buf, r->buf + r->skip, r->len - r->skip);
    r->len -= r->skip;
    r->skip = 0;
  }
  for (;;) {
    char* nl = r->len ? memchr(r->buf, '\n', r->len) : 0;
    if (nl) {
      *nl = 0;
      r->skip = (size_t)(nl - r->buf) + 1;
      return r->buf;
    }
    if (r->len + 4096 + 1 > r->cap) {
      if (r->cap > (1u << 22)) return 0;  // a line of more than 4 MB: not the app
      size_t cap = r->cap ? r->cap * 2 : 8192;
      char* b = realloc(r->buf, cap);
      if (!b) return 0;
      r->buf = b;
      r->cap = cap;
    }
    ssize_t n = read(r->fd, r->buf + r->len, 4096);
    if (n <= 0) return 0;
    r->len += (size_t)n;
  }
}

static inline void sms_reader_free(struct sms_reader* r) {
  free(r->buf);
  r->buf = 0;
  r->len = r->cap = r->skip = 0;
}
