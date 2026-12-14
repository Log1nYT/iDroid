// SPDX-License-Identifier: GPL-3.0-or-later
#include "cpu.h"

#include <dirent.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>

#include "log.h"

namespace idroid::cpu {
namespace {

// Below normal: about a tenth of a contended core, as Priorities.java gives the same daemons.
constexpr int kBackgroundNice = 10;

const char* const kBackground[] = {
    "mediaanalysisd", "photoanalysisd", "spotlightknowledged", "corespotlightd",
    "knowledgeconstructiond", "duetexpertd", "suggestd", "triald", "mobileassetd",
    "softwareupdated", "biomesyncd", "coreduetd", "intelligenceplatformd", "siriknowledged",
    "routined", "PerfPowerServices", "contextstored", "searchpartyd", "cloudd",
    "mediastream.mstreamd", "deleted", "OTACrashCopier", "ReportCrash", "spindump",
    "tailspind", "dprivacyd", "parsecd", "proactived", "itunescloudd", "bookassetd",
    "appstorecomponentsd", "healthd", "rtcreportingd", "symptomsd-diag", "analyticsd",
    "inputanalyticsd", "biomed", "geoanalyticsd", "wifianalyticsd", "aggregated",
    "ckdiscretionaryd", "amsengagementd", "feedbackd", "translationd", "sociallayerd",
    "searchd", "ScreenTimeAgent", "siriactionsd", "gamed", "dmd", "remindd",
};

std::atomic<bool> g_camera_held{false};

long read_long(const char* path) {
  FILE* f = fopen(path, "re");
  if (!f) return -1;
  long v = -1;
  if (fscanf(f, "%ld", &v) != 1) v = -1;
  fclose(f);
  return v;
}

// The efficient cores: those of the lowest top frequency (or capacity). Empty where the phone
// does not say, or every core is the same.
bool efficient_cores(cpu_set_t* set) {
  static int cached = -1;  // -1 unknown, 0 none, 1 found
  static cpu_set_t found;
  if (cached < 0) {
    long value[CPU_SETSIZE];
    int n = 0;
    for (; n < 64; ++n) {
      char path[96];
      snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", n);
      long v = read_long(path);
      if (v <= 0) {
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        v = read_long(path);
      }
      if (v <= 0) break;
      value[n] = v;
    }
    long lo = -1, hi = -1;
    for (int i = 0; i < n; ++i) {
      if (lo < 0 || value[i] < lo) lo = value[i];
      if (value[i] > hi) hi = value[i];
    }
    CPU_ZERO(&found);
    int count = 0;
    if (n > 1 && lo < hi)
      for (int i = 0; i < n; ++i)
        if (value[i] == lo) CPU_SET(i, &found), ++count;
    cached = count > 0 && count < n ? 1 : 0;
  }
  if (cached != 1) return false;
  *set = found;
  return true;
}

bool every_core(cpu_set_t* set) {
  CPU_ZERO(set);
  long n = sysconf(_SC_NPROCESSORS_CONF);
  if (n <= 0 || n > CPU_SETSIZE) return false;
  for (long i = 0; i < n; ++i) CPU_SET(i, set);
  return true;
}

bool hold_on_efficient(const char* what) {
  cpu_set_t set;
  if (!efficient_cores(&set)) return false;
  // The calling thread only (tid 0); the threads it starts inherit the mask.
  if (sched_setaffinity(0, sizeof set, &set) != 0) return false;
  logf("cpu: %s on the efficient cores (%d)", what, CPU_COUNT(&set));
  return true;
}

}  // namespace

void place(const char* path) {
  g_camera_held.store(false);
  const char* base = strrchr(path, '/');
  base = base ? base + 1 : path;
  for (const char* name : kBackground) {
    if (strcmp(base, name)) continue;
    hold_on_efficient(base);
    setpriority(PRIO_PROCESS, 0, kBackgroundNice);  // this thread; inherited like the mask
    return;
  }
  if (!strcmp(path, "/usr/libexec/cameracaptured") && hold_on_efficient("the camera service, until a camera opens"))
    g_camera_held.store(true);
}

void camera_opened() {
  if (!g_camera_held.exchange(false)) return;
  cpu_set_t all;
  if (!every_core(&all)) return;
  DIR* d = opendir("/proc/self/task");
  if (!d) return;
  int moved = 0;
  while (dirent* e = readdir(d)) {
    int tid = atoi(e->d_name);
    if (tid > 0 && !sched_setaffinity(tid, sizeof all, &all)) ++moved;
  }
  closedir(d);
  logf("cpu: a camera opened; the camera service's %d threads may use every core", moved);
}

}  // namespace idroid::cpu
