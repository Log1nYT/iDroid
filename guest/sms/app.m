// SPDX-License-Identifier: GPL-3.0-or-later

// Daily SMS (DailySMS.app): the phone's SMS in iOS. A list of conversations, each one's
// messages, a reply and a new message, all through the Android app's SMS link (link.h), which
// reads Android's SMS store and sends through the SIM. New messages come as notifications
// (idroid-sms.m) and refresh what is open. Original screens of UIKit's own table views.
#import "runtime.h"
#include "link.h"

struct tm {
  int tm_sec, tm_min, tm_hour, tm_mday, tm_mon, tm_year, tm_wday, tm_yday, tm_isdst;
  long tm_gmtoff;
  char* tm_zone;
};
typedef long time_t;
extern time_t time(time_t*);
extern struct tm* localtime_r(const time_t*, struct tm*);
extern size_t strftime(char*, size_t, const char*, const struct tm*);
extern long long strtoll(const char*, char**, int);

static NSString* S(const char* s) { return [NSString stringWithUTF8String:s ? s : ""]; }

// "14:05" today, "12.12 14:05" another day.
static NSString* when(NSString* ms) {
  time_t t = (time_t)(strtoll([ms UTF8String], 0, 10) / 1000), now = time(0);
  struct tm a, b;
  localtime_r(&t, &a);
  localtime_r(&now, &b);
  char out[32];
  bool today = a.tm_year == b.tm_year && a.tm_yday == b.tm_yday;
  strftime(out, sizeof out, today ? "%H:%M" : "%d.%m %H:%M", &a);
  return S(out);
}

// One request to the Android app: its "end"-terminated answer as rows (arrays of strings) of
// lines starting with `tag`, retained; nil where the app is not there. Not on the main thread.
static NSMutableArray* ask(const char* request, const char* tag, int fields) {
  int fd = sms_connect();
  if (fd < 0) return nil;
  NSMutableArray* rows = nil;
  if (sms_send_all(fd, request, strlen(request))) {
    rows = [[cls("NSMutableArray") alloc] init];
    struct sms_reader r = {fd};
    for (char* line; (line = sms_line(&r)) && __builtin_strcmp(line, "end"); ) {
      char* f[8];
      int n = sms_fields(line, f, fields + 1);
      if (n != fields + 1 || __builtin_strcmp(f[0], tag)) continue;
      id row[8];
      for (int i = 0; i < fields; i++) row[i] = S(f[i + 1]);
      [rows addObject:[cls("NSArray") arrayWithObjects:row count:(NSUInteger)fields]];
    }
    sms_reader_free(&r);
  }
  close(fd);
  return rows;
}

// Sends `text` to `address`: nil when the app took it, else why not. Not on the main thread.
static NSString* send_sms(NSString* address, NSString* text) {
  char* a = sms_escape([address UTF8String]);
  char* t = sms_escape([text UTF8String]);
  NSString* why = S("Немає зв'язку з Android");
  if (a && t) {
    size_t n = strlen(a) + strlen(t) + 16;
    char* req = malloc(n);
    snprintf(req, n, "send\t%s\t%s\n", a, t);
    int fd = sms_connect();
    if (fd >= 0) {
      if (sms_send_all(fd, req, strlen(req))) {
        struct sms_reader r = {fd};
        char* line = sms_line(&r);
        if (line && !__builtin_strcmp(line, "ok")) why = nil;
        else if (line && !__builtin_strncmp(line, "err\t", 4)) {
          sms_unescape(line + 4);
          why = S(line + 4);
        }
        sms_reader_free(&r);
      }
      close(fd);
    }
    free(req);
  }
  free(a);
  free(t);
  return why;
}

static void say(id vc, NSString* title, NSString* message) {
  id alert = [cls("UIAlertController") alertControllerWithTitle:title message:message
                                                 preferredStyle:UIAlertControllerStyleAlert];
  [alert addAction:[cls("UIAlertAction") actionWithTitle:S("OK") style:UIAlertActionStyleCancel handler:nil]];
  [vc presentViewController:alert animated:YES completion:nil];
}

@interface SMSMessages : UITableViewController {
@public
  NSString* thread;
  NSString* address;
  NSMutableArray* rows;
  BOOL loading;
}
- (void)reload;
@end

@interface SMSThreads : UITableViewController {
@public
  NSMutableArray* rows;
  BOOL failed;
  BOOL loading;
}
- (void)reload;
@end

static SMSThreads* g_threads;
static SMSMessages* g_open;  // the conversation on the screen, if any

// Asks for the text (and the number, for a new message) and sends it.
static void compose(id vc, NSString* address) {
  BOOL fresh = address == nil;
  id alert = [cls("UIAlertController") alertControllerWithTitle:fresh ? S("Нове повідомлення") : S("Відповідь")
                                                        message:fresh ? nil : address
                                                 preferredStyle:UIAlertControllerStyleAlert];
  if (fresh)
    [alert addTextFieldWithConfigurationHandler:^(id field) {
      [field setPlaceholder:S("Номер")];
      [field setKeyboardType:UIKeyboardTypePhonePad];
    }];
  [alert addTextFieldWithConfigurationHandler:^(id field) {
    [field setPlaceholder:S("Повідомлення")];
  }];
  [alert addAction:[cls("UIAlertAction") actionWithTitle:S("Скасувати") style:UIAlertActionStyleCancel handler:nil]];
  [address retain];
  [alert addAction:[cls("UIAlertAction") actionWithTitle:S("Надіслати") style:UIAlertActionStyleDefault handler:^(id action) {
    NSArray* fields = [alert textFields];
    NSString* to = fresh ? [[fields firstObject] text] : address;
    NSString* text = [[fields lastObject] text];
    if (![to length] || ![text length]) return;
    [to retain];
    [text retain];
    dispatch_async(dispatch_get_global_queue(0, 0), ^{
      NSString* why = send_sms(to, text);
      [why retain];
      dispatch_async(dispatch_get_main_queue(), ^{
        if (why) say(vc, S("Не надіслано"), why);
        [g_threads reload];
        if (g_open) [g_open reload];
        [why release];
        [to release];
        [text release];
      });
    });
  }]];
  [vc presentViewController:alert animated:YES completion:nil];
}

@implementation SMSMessages

- (void)viewDidLoad {
  [super viewDidLoad];
  [[self tableView] setEstimatedRowHeight:64];
  [[self tableView] setTableFooterView:[[cls("UIView") alloc] init]];
  id reply = [[cls("UIBarButtonItem") alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemCompose
                                                                  target:self
                                                                  action:@selector(reply)];
  [[self navigationItem] setRightBarButtonItem:reply];
  [[self navigationItem] setLargeTitleDisplayMode:2];  // never
  [reply release];
}

- (void)viewWillAppear:(BOOL)animated {
  [super viewWillAppear:animated];
  g_open = self;
  [self reload];
}

- (void)viewWillDisappear:(BOOL)animated {
  [super viewWillDisappear:animated];
  if (g_open == self) g_open = nil;
}

- (void)reply {
  compose(self, address);
}

- (void)reload {
  if (loading) return;
  loading = YES;
  char req[96];
  snprintf(req, sizeof req, "messages\t%s\n", [thread UTF8String]);
  NSString* copy = S(req);
  [copy retain];
  [self retain];
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    NSMutableArray* got = ask([copy UTF8String], "m", 4);
    dispatch_async(dispatch_get_main_queue(), ^{
      loading = NO;
      if (got) {
        [rows release];
        rows = got;
        [[self tableView] reloadData];
        if ([rows count])
          [[self tableView] scrollToRowAtIndexPath:[cls("NSIndexPath") indexPathForRow:(NSInteger)[rows count] - 1 inSection:0]
                                  atScrollPosition:UITableViewScrollPositionBottom
                                          animated:NO];
      }
      [copy release];
      [self release];
    });
  });
}

- (NSInteger)numberOfSectionsInTableView:(id)tv {
  return 1;
}

- (NSInteger)tableView:(id)tv numberOfRowsInSection:(NSInteger)section {
  return (NSInteger)[rows count];
}

- (id)tableView:(id)tv cellForRowAtIndexPath:(NSIndexPath*)path {
  id cell = [tv dequeueReusableCellWithIdentifier:S("m")];
  if (!cell) cell = [[[cls("UITableViewCell") alloc] initWithStyle:UITableViewCellStyleSubtitle reuseIdentifier:S("m")] autorelease];
  NSArray* row = [rows objectAtIndex:(NSUInteger)[path row]];
  BOOL mine = !__builtin_strcmp([[row objectAtIndex:1] UTF8String], "2");
  id text = [cell textLabel], detail = [cell detailTextLabel];
  [text setText:[row objectAtIndex:3]];
  [text setNumberOfLines:0];
  [text setTextAlignment:mine ? NSTextAlignmentRight : NSTextAlignmentLeft];
  [text setTextColor:mine ? [cls("UIColor") systemBlueColor] : [cls("UIColor") labelColor]];
  [detail setText:when([row objectAtIndex:2])];
  [detail setTextAlignment:mine ? NSTextAlignmentRight : NSTextAlignmentLeft];
  [detail setTextColor:[cls("UIColor") secondaryLabelColor]];
  [cell setSelectionStyle:UITableViewCellSelectionStyleNone];
  return cell;
}

@end

@implementation SMSThreads

- (void)viewDidLoad {
  [super viewDidLoad];
  [self setTitle:S("SMS")];
  [[self tableView] setEstimatedRowHeight:64];
  id write = [[cls("UIBarButtonItem") alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemCompose
                                                                  target:self
                                                                  action:@selector(write)];
  [[self navigationItem] setRightBarButtonItem:write];
  [write release];
}

- (void)viewWillAppear:(BOOL)animated {
  [super viewWillAppear:animated];
  [self reload];
}

- (void)write {
  compose(self, nil);
}

- (void)reload {
  if (loading) return;
  loading = YES;
  [self retain];
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    NSMutableArray* got = ask("threads\n", "t", 5);
    dispatch_async(dispatch_get_main_queue(), ^{
      loading = NO;
      failed = got == nil;
      if (got) {
        [rows release];
        rows = got;
      }
      [[self tableView] reloadData];
      [self release];
    });
  });
}

- (NSInteger)numberOfSectionsInTableView:(id)tv {
  return 1;
}

- (NSInteger)tableView:(id)tv numberOfRowsInSection:(NSInteger)section {
  return [rows count] ? (NSInteger)[rows count] : 1;  // else one row that says why it is empty
}

- (id)tableView:(id)tv cellForRowAtIndexPath:(NSIndexPath*)path {
  id cell = [tv dequeueReusableCellWithIdentifier:S("t")];
  if (!cell) cell = [[[cls("UITableViewCell") alloc] initWithStyle:UITableViewCellStyleSubtitle reuseIdentifier:S("t")] autorelease];
  id text = [cell textLabel], detail = [cell detailTextLabel];
  [detail setTextColor:[cls("UIColor") secondaryLabelColor]];
  if (![rows count]) {
    [text setText:failed ? S("Немає зв'язку з Android") : S("Повідомлень немає")];
    [detail setText:failed ? S("Daily OS має бути відкрита, з доступом до SMS у налаштуваннях Android") : S("")];
    [detail setNumberOfLines:0];
    [cell setAccessoryType:0];
    [cell setSelectionStyle:UITableViewCellSelectionStyleNone];
    return cell;
  }
  NSArray* row = [rows objectAtIndex:(NSUInteger)[path row]];
  NSString* name = [row objectAtIndex:2];
  [text setText:[name length] ? name : [row objectAtIndex:1]];
  [text setFont:[cls("UIFont") boldSystemFontOfSize:17]];
  char line[64];
  snprintf(line, sizeof line, "%s · ", [when([row objectAtIndex:3]) UTF8String]);
  NSString* snippet = [row objectAtIndex:4];
  size_t n = strlen(line) + strlen([snippet UTF8String]) + 1;
  char* both = malloc(n);
  snprintf(both, n, "%s%s", line, [snippet UTF8String]);
  [detail setText:S(both)];
  free(both);
  [detail setNumberOfLines:2];
  [cell setAccessoryType:UITableViewCellAccessoryDisclosureIndicator];
  [cell setSelectionStyle:3];  // default
  return cell;
}

- (void)tableView:(id)tv didSelectRowAtIndexPath:(NSIndexPath*)path {
  [tv deselectRowAtIndexPath:path animated:YES];
  if (![rows count]) return;
  NSArray* row = [rows objectAtIndex:(NSUInteger)[path row]];
  SMSMessages* m = [[SMSMessages alloc] initWithStyle:UITableViewStylePlain];
  m->thread = [[row objectAtIndex:0] retain];
  m->address = [[row objectAtIndex:1] retain];
  NSString* name = [row objectAtIndex:2];
  [m setTitle:[name length] ? name : m->address];
  [[self navigationController] pushViewController:m animated:YES];
  [m release];
}

@end

// New messages while the app is open: the list and the open conversation follow.
static void follow(void) {
  for (;;) {
    int fd = sms_connect();
    if (fd < 0) {
      sleep(5);
      continue;
    }
    if (sms_send_all(fd, "watch\n", 6)) {
      struct sms_reader r = {fd};
      while (sms_line(&r))
        dispatch_async(dispatch_get_main_queue(), ^{
          [g_threads reload];
          if (g_open) [g_open reload];
        });
      sms_reader_free(&r);
    }
    close(fd);
    sleep(2);
  }
}

@interface SMSAppDelegate : NSObject {
  id window;
}
@end

@implementation SMSAppDelegate

- (BOOL)application:(id)app didFinishLaunchingWithOptions:(id)options {
  window = [[cls("UIWindow") alloc] initWithFrame:[[cls("UIScreen") mainScreen] bounds]];
  g_threads = [[SMSThreads alloc] initWithStyle:UITableViewStylePlain];
  id nav = [[cls("UINavigationController") alloc] initWithRootViewController:g_threads];
  [[nav navigationBar] setPrefersLargeTitles:YES];
  [window setRootViewController:nav];
  [window makeKeyAndVisible];
  [nav release];
  id center = [cls("UNUserNotificationCenter") currentNotificationCenter];
  [center requestAuthorizationWithOptions:UNAuthorizationOptionAlert | UNAuthorizationOptionSound | UNAuthorizationOptionBadge
                        completionHandler:^(BOOL granted, NSError* e) {
                          NSLog(@"DailySMS: notifications %s", granted ? "allowed" : "not allowed");
                        }];
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    follow();
  });
  return YES;
}

@end

int main(int argc, char* argv[]) {
  dlopen("/System/Library/Frameworks/UserNotifications.framework/UserNotifications", RTLD_NOW);
  return UIApplicationMain(argc, argv, nil, S("SMSAppDelegate"));
}
