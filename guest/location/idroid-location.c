// SPDX-License-Identifier: GPL-3.0-or-later

// idroid-location: iOS's location from Android's. The app (LocationLink) connects to a Unix
// socket this daemon serves inside the root, /private/var/mobile/idroid-location.sock, and
// writes one line for each fix Android gives it (fields tab-separated, the line ends in '\n'):
//
//   IDLC1 latitude longitude altitude hAccuracy vAccuracy course speed unixMillis
//   IDLC1 off                     (no location from Android: iOS's own again)
//
// Degrees, metres, metres a second; a negative accuracy, course or speed is "not known", as
// CoreLocation has them. Each fix goes to locationd as the location Xcode's location
// simulation sets on a phone (CoreLocation's CLSimulationManager): every app that asks iOS
// for its location gets it, with iOS's own permission prompts. When the app's connection
// ends, the simulation stops.
//
// Written in C against the Objective-C runtime, like guest/statusd, so that it builds without
// Apple's SDK (scripts/build-location-linux.sh). Where CoreLocation or the class is missing
// it logs one line and exits 0, which its launchd job does not restart.
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef long ssize_t;
typedef uint32_t socklen_t;
typedef struct _opaque_pthread* pthread_t;
struct sockaddr;
struct sockaddr_un {
  uint8_t sun_len, sun_family;
  char sun_path[104];
};
#define AF_UNIX 1
#define SOCK_STREAM 1
#define RTLD_NOW 2
#define SIGPIPE 13
#define SIG_IGN ((void (*)(int))1)
#define LOG_ERR 3
#define LOG_NOTICE 5
extern void* dlopen(const char*, int);
extern char* dlerror(void);
extern int pthread_create(pthread_t*, const void* attr, void* (*)(void*), void*);
extern void (*signal(int, void (*)(int)))(int);
extern void syslog(int, const char*, ...);
extern int socket(int, int, int);
extern int bind(int, const struct sockaddr*, socklen_t);
extern int listen(int, int);
extern int accept(int, struct sockaddr*, socklen_t*);
extern ssize_t read(int, void*, size_t);
extern int close(int);
extern int unlink(const char*);
extern int chmod(const char*, uint16_t);
extern double strtod(const char*, char**);
extern char* strsep(char**, const char*);
extern size_t strlcpy(char*, const char*, size_t);
extern int strcmp(const char*, const char*);
extern void* memchr(const void*, int, size_t);
extern void* memmove(void*, const void*, size_t);
extern void exit(int) __attribute__((noreturn));
extern void dispatch_main(void) __attribute__((noreturn));

typedef void* id;
typedef void* SEL;
typedef void* Class;
extern Class objc_getClass(const char*);
extern SEL sel_registerName(const char*);
extern Class object_getClass(id);
extern bool class_respondsToSelector(Class, SEL);
extern void objc_msgSend(void);
extern void* objc_autoreleasePoolPush(void);
extern void objc_autoreleasePoolPop(void*);
extern id CFDateCreate(void* alloc, double at);  // an NSDate (toll-free bridged)
extern void CFRelease(id);

#define SOCKET_PATH "/private/var/mobile/idroid-location.sock"
#define CORE_LOCATION "/System/Library/Frameworks/CoreLocation.framework/CoreLocation"
#define MSG(ret, ...) ((ret (*)(id, SEL, ##__VA_ARGS__))objc_msgSend)
#define S(name) sel_registerName(name)
// Seconds from 1970 to CoreFoundation's reference date, 2001-01-01.
#define UNIX_TO_CF 978307200.0

// CLLocationCoordinate2D: two doubles, passed in d0 and d1 on arm64 like the doubles after it.
typedef struct { double latitude, longitude; } Coordinate;

static Class gLocation, gSimulation;
static id gManager;
static bool gSimulating;

static const char* const kInit =
    "initWithCoordinate:altitude:horizontalAccuracy:verticalAccuracy:course:speed:timestamp:";

struct Fix {
  double lat, lon, alt, hacc, vacc, course, speed, millis;
};

static void stop(void) {
  if (!gManager || !gSimulating) return;
  void* pool = objc_autoreleasePoolPush();
  MSG(void)(gManager, S("stopLocationSimulation"));
  MSG(void)(gManager, S("clearSimulatedLocations"));
  MSG(void)(gManager, S("flush"));
  objc_autoreleasePoolPop(pool);
  gSimulating = false;
  syslog(LOG_NOTICE, "idroid-location: Android's location stopped; iOS's own again");
}

static void deliver(const struct Fix* f) {
  void* pool = objc_autoreleasePoolPush();
  if (!gManager) gManager = MSG(id)(MSG(id)(gSimulation, S("alloc")), S("init"));
  id when = CFDateCreate(NULL, f->millis / 1000.0 - UNIX_TO_CF);
  Coordinate c = {f->lat, f->lon};
  id loc = MSG(id, Coordinate, double, double, double, double, double, id)(
      MSG(id)(gLocation, S("alloc")), S(kInit), c, f->alt, f->hacc, f->vacc, f->course, f->speed, when);
  if (gManager && loc) {
    // As Xcode's own simulation sets one place: the list emptied, the fix in, sent, started.
    MSG(void)(gManager, S("stopLocationSimulation"));
    MSG(void)(gManager, S("clearSimulatedLocations"));
    MSG(void, id)(gManager, S("appendSimulatedLocation:"), loc);
    MSG(void)(gManager, S("flush"));
    MSG(void)(gManager, S("startLocationSimulation"));
    if (!gSimulating) syslog(LOG_NOTICE, "idroid-location: iOS's location now comes from Android");
    gSimulating = true;
  }
  if (loc) MSG(void)(loc, S("release"));
  if (when) CFRelease(when);
  objc_autoreleasePoolPop(pool);
}

// One line of the app's: 1 a fix, 0 "off", -1 not a line of this kind.
static int parse(char* line, struct Fix* f) {
  char* p[10];
  int n = 0;
  for (char* s = line; n < 10 && s;) p[n++] = strsep(&s, "\t");
  if (n < 2 || strcmp(p[0], "IDLC1")) return -1;
  if (!strcmp(p[1], "off")) return 0;
  if (n < 9) return -1;
  double* v[] = {&f->lat, &f->lon, &f->alt, &f->hacc, &f->vacc, &f->course, &f->speed, &f->millis};
  for (int i = 0; i < 8; ++i) {
    char* end;
    *v[i] = strtod(p[i + 1], &end);
    if (end == p[i + 1]) return -1;
  }
  if (f->lat < -90 || f->lat > 90 || f->lon < -180 || f->lon > 180 || f->hacc <= 0) return -1;
  return 1;
}

static void serve_client(int c) {
  char buf[512];
  size_t have = 0;
  for (;;) {
    ssize_t n = read(c, buf + have, sizeof buf - 1 - have);
    if (n <= 0) break;
    have += (size_t)n;
    buf[have] = 0;
    char* nl;
    while ((nl = memchr(buf, '\n', have))) {
      *nl = 0;
      struct Fix f;
      int kind = parse(buf, &f);
      if (kind == 1) deliver(&f);
      else if (kind == 0) stop();
      have -= (size_t)(nl + 1 - buf);
      memmove(buf, nl + 1, have);
    }
    if (have == sizeof buf - 1) have = 0;  // a line too long: dropped
  }
  stop();
}

static void* serve(void* arg) {
  (void)arg;
  int fd = socket(AF_UNIX, SOCK_STREAM, 0);
  struct sockaddr_un a = {.sun_len = sizeof a, .sun_family = AF_UNIX};
  strlcpy(a.sun_path, SOCKET_PATH, sizeof a.sun_path);
  unlink(SOCKET_PATH);
  if (fd < 0 || bind(fd, (struct sockaddr*)&a, sizeof a) || listen(fd, 1)) {
    syslog(LOG_ERR, "idroid-location: cannot serve %s", SOCKET_PATH);
    exit(0);
  }
  chmod(SOCKET_PATH, 0600);
  for (;;) {
    int c = accept(fd, NULL, NULL);
    if (c < 0) continue;
    serve_client(c);
    close(c);
  }
  return NULL;
}

int main(void) {
  signal(SIGPIPE, SIG_IGN);
  if (!dlopen(CORE_LOCATION, RTLD_NOW)) {
    syslog(LOG_NOTICE, "idroid-location: no CoreLocation: %s", dlerror());
    return 0;
  }
  gLocation = objc_getClass("CLLocation");
  gSimulation = objc_getClass("CLSimulationManager");
  if (!gLocation || !gSimulation || !class_respondsToSelector(gLocation, S(kInit)) ||
      !class_respondsToSelector(gSimulation, S("appendSimulatedLocation:")) ||
      !class_respondsToSelector(gSimulation, S("startLocationSimulation"))) {
    syslog(LOG_NOTICE, "idroid-location: this firmware's CoreLocation has no location simulation as expected; exiting");
    return 0;
  }
  pthread_t t;
  if (pthread_create(&t, NULL, serve, NULL)) return 0;
  dispatch_main();  // CoreLocation's connection to locationd may answer on the main queue
}
