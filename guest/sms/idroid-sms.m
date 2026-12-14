// SPDX-License-Identifier: GPL-3.0-or-later

// idroid-sms (/usr/libexec/idroid-sms): shows each SMS that reaches the phone as an iOS
// notification of Daily SMS (app.m), whether the app runs or not. It watches the Android app's
// SMS link (link.h) and posts the notification in the app's name, as a system service may
// (UNUserNotificationCenter's center for another bundle). A tap opens Daily SMS. Where the
// notification service refuses, the message is still in Daily SMS.
#import "runtime.h"
#include "link.h"

#define APP_ID "dev.idroid.dailysms"

static id center(void) {
  static id c;
  if (!c) {
    id k = cls("UNUserNotificationCenter");
    if (k) c = [[k alloc] initWithBundleIdentifier:[NSString stringWithUTF8String:APP_ID]];
  }
  return c;
}

static void notify(const char* thread, const char* address, const char* name, const char* text) {
  id c = center();
  if (!c) {
    NSLog(@"idroid-sms: no notification center");
    return;
  }
  id content = [[cls("UNMutableNotificationContent") alloc] init];
  [content setTitle:[NSString stringWithUTF8String:*name ? name : address]];
  [content setBody:[NSString stringWithUTF8String:text]];
  [content setThreadIdentifier:[NSString stringWithUTF8String:thread]];
  [content setSound:[cls("UNNotificationSound") defaultSound]];
  id keys[2] = {[NSString stringWithUTF8String:"thread"], [NSString stringWithUTF8String:"address"]};
  id values[2] = {[NSString stringWithUTF8String:thread], [NSString stringWithUTF8String:address]};
  [content setUserInfo:[cls("NSDictionary") dictionaryWithObjects:values forKeys:keys count:2]];
  char ident[64];
  static unsigned serial;
  snprintf(ident, sizeof ident, "sms-%u", ++serial);
  id request = [cls("UNNotificationRequest") requestWithIdentifier:[NSString stringWithUTF8String:ident]
                                                          content:content
                                                          trigger:nil];
  [c addNotificationRequest:request withCompletionHandler:^(NSError* e) {
    if (e) NSLog(@"idroid-sms: the notification was refused (%ld)", (long)[e code]);
  }];
  [content release];
}

static void watch(void) {
  unsigned wait = 2;
  for (;;) {
    int fd = sms_connect();
    if (fd < 0) {
      sleep(wait);
      if (wait < 30) wait *= 2;  // the app may not be up yet: try now and then, not all the time
      continue;
    }
    wait = 2;
    if (!sms_send_all(fd, "watch\n", 6)) {
      close(fd);
      continue;
    }
    NSLog(@"idroid-sms: watching the phone's SMS");
    struct sms_reader r = {fd};
    for (char* line; (line = sms_line(&r)); ) {
      char* f[5];
      if (sms_fields(line, f, 5) == 5 && !__builtin_strcmp(f[0], "new")) notify(f[1], f[2], f[3], f[4]);
    }
    sms_reader_free(&r);
    close(fd);
  }
}

int main(void) {
  dlopen("/System/Library/Frameworks/UserNotifications.framework/UserNotifications", RTLD_NOW);
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    watch();
  });
  dispatch_main();
}
