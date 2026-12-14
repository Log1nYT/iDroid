// SPDX-License-Identifier: GPL-3.0-or-later

// Face set-up in iOS's own Settings: a library that Settings loads (--program-env Preferences,
// Kernel.java) and that adds, at the top of Settings' "Face ID & Passcode" page, a group
// "Обличчя через камеру". Its row opens a page of its own here that sets up the face that opens
// iOS's lock screen, or removes it. The Android app does the looking (FaceLink.java,
// FaceEnroller): its front camera takes a few views of the face while the user turns their
// head, and keeps their numbers, never a picture. Nothing here touches iOS's own biometric
// stack: the page only talks to the Android app. Original screens of UIKit's own table views.
#import "../sms/runtime.h"
#include "../sms/link.h"

// What this app uses beyond guest/sms's declarations (Apple's public API documentation).
extern long long strtoll(const char*, char**, int);
@interface NSIndexPath (Face)
- (NSInteger)section;
@end
@interface UIColor (Face)
+ (id)systemRedColor;
@end
@interface UIWindow (Face)
- (id)rootViewController;
@end
@interface UINavigationController (Face)
- (NSArray*)viewControllers;
@end
@interface UIViewController (Face)
- (void)stop;
- (NSString*)title;
@end
@interface NSObject (Face)
- (BOOL)isKindOfClass:(Class)c;
@end

// The Objective-C runtime's functions this library hooks Settings with (Apple's public
// documentation of objc/runtime.h).
typedef void (*IMP)(void);
typedef struct objc_method* Method;
extern Method class_getInstanceMethod(Class, SEL);
extern IMP method_getImplementation(Method);
extern IMP method_setImplementation(Method, IMP);
extern BOOL class_addMethod(Class, SEL, IMP, const char*);
extern Class object_getClass(id);
extern const char* class_getName(Class);
extern char* strstr(const char*, const char*);

// What this library uses of Settings' own Preferences framework, looked up at run time
// (PSListController, PSSpecifier), as documented for Settings' bundles.
@interface NSObject (Preferences)
+ (id)groupSpecifierWithName:(NSString*)name;
+ (id)preferenceSpecifierNamed:(NSString*)name target:(id)target set:(SEL)set get:(SEL)get
                        detail:(Class)detail cell:(NSInteger)cell edit:(Class)edit;
- (void)setProperty:(id)value forKey:(NSString*)key;
- (void)setIdentifier:(NSString*)ident;
- (void)setButtonAction:(SEL)action;
- (id)specifierForID:(NSString*)ident;
- (id)specifier;
- (NSString*)name;
- (void)insertContiguousSpecifiers:(NSArray*)specs atIndex:(NSInteger)index animated:(BOOL)animated;
@end

#define FACE_SOCKET "/private/var/idroid/face.sock"

static NSString* S(const char* s) { return [NSString stringWithUTF8String:s ? s : ""]; }

static int face_connect(void) {
  struct sockaddr_un a = {sizeof a, AF_UNIX, FACE_SOCKET};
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

// One request with a one-line answer, into `out` ("" where the app is not there).
static void ask_line(const char* request, char* out, size_t cap) {
  out[0] = 0;
  int fd = face_connect();
  if (fd < 0) return;
  if (sms_send_all(fd, request, strlen(request))) {
    struct sms_reader r = {fd};
    char* line = sms_line(&r);
    if (line) snprintf(out, cap, "%s", line);
    sms_reader_free(&r);
  }
  close(fd);
}

enum { LINK_UNKNOWN, LINK_NONE, LINK_OFF, LINK_ON };

@interface DailyOSFaceScreen : UITableViewController {
@public
  int state;           // LINK_*
  BOOL enrolling;
  int kept, need;
  int fd;              // the open "enroll" connection, or -1
  NSString* hint;      // what to do now, while setting up
  NSString* result;    // how the last setup ended
}
- (void)reload;
@end

static NSString* hint_words(const char* h) {
  if (!__builtin_strcmp(h, "noface")) return S("Обличчя не видно: тримайте телефон перед собою");
  if (!__builtin_strcmp(h, "closer")) return S("Трохи ближче до камери");
  return S("Повільно повертайте голову по колу");
}

static NSString* why_words(const char* w) {
  if (!__builtin_strcmp(w, "time")) return S("Задовго. Спробуйте ще раз і повертайте голову повільно");
  if (!__builtin_strcmp(w, "camera-permission"))
    return S("Daily OS не має доступу до камери. Дозвольте його, коли Daily OS спитає під час запуску");
  if (!__builtin_strcmp(w, "save")) return S("Не вдалося зберегти. Спробуйте ще раз");
  if (!__builtin_strncmp(w, "camera", 6)) return S("Камера зайнята іншою програмою. Закрийте камеру й спробуйте ще раз");
  return S("Не вийшло. Спробуйте ще раз");
}

@implementation DailyOSFaceScreen

- (void)viewDidLoad {
  [super viewDidLoad];
  [self setTitle:S("Обличчя")];
  fd = -1;
}

- (void)viewWillAppear:(BOOL)animated {
  [super viewWillAppear:animated];
  [self reload];
}

- (void)viewWillDisappear:(BOOL)animated {
  [super viewWillDisappear:animated];
  [self stop];
}

- (void)stop {
  if (fd >= 0) {
    close(fd);  // the Android app stops the camera when the connection goes
    fd = -1;
  }
  if (enrolling) {
    enrolling = NO;
    [[self tableView] reloadData];
  }
}

- (void)reload {
  [self retain];
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    char line[64];
    ask_line("status\n", line, sizeof line);
    int s = !line[0] ? LINK_NONE : !__builtin_strcmp(line, "enrolled\t1") ? LINK_ON : LINK_OFF;
    dispatch_async(dispatch_get_main_queue(), ^{
      state = s;
      [[self tableView] reloadData];
      [self release];
    });
  });
}

- (void)enroll {
  if (enrolling) return;
  int c = face_connect();
  if (c < 0) {
    state = LINK_NONE;
    [[self tableView] reloadData];
    return;
  }
  if (!sms_send_all(c, "enroll\n", 7)) {
    close(c);
    return;
  }
  fd = c;
  enrolling = YES;
  kept = 0;
  need = 6;
  [hint release];
  hint = [S("Дивіться в камеру й повільно повертайте голову по колу") retain];
  [result release];
  result = nil;
  [[self tableView] reloadData];
  [self retain];
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    struct sms_reader r = {c};
    for (char* line; (line = sms_line(&r)); ) {
      char* f[5];
      int n = sms_fields(line, f, 5);
      if (n == 4 && !__builtin_strcmp(f[0], "step")) {
        int k = (int)strtoll(f[1], 0, 10), all = (int)strtoll(f[2], 0, 10);
        NSString* h = [hint_words(f[3]) retain];
        dispatch_async(dispatch_get_main_queue(), ^{
          if (fd == c) {
            kept = k;
            need = all > 0 ? all : 6;
            [hint release];
            hint = h;
            [[self tableView] reloadData];
          } else {
            [h release];
          }
        });
      } else if (n >= 2 && !__builtin_strcmp(f[0], "done")) {
        BOOL ok = !__builtin_strcmp(f[1], "ok");
        NSString* w = [(ok ? S("Готово. Тепер екран блокування відкривається, коли камера бачить вас") : why_words(n > 2 ? f[2] : "")) retain];
        dispatch_async(dispatch_get_main_queue(), ^{
          if (fd == c) {
            close(fd);
            fd = -1;
            enrolling = NO;
            [result release];
            result = w;
            if (ok) state = LINK_ON;
            [[self tableView] reloadData];
            [self reload];
          } else {
            [w release];
          }
        });
        break;
      }
    }
    sms_reader_free(&r);
    dispatch_async(dispatch_get_main_queue(), ^{
      if (fd == c) [self stop];  // the link went away
      [self release];
    });
  });
}

- (void)forget {
  id alert = [cls("UIAlertController") alertControllerWithTitle:S("Видалити обличчя?")
                                                        message:S("Екран блокування тоді відкриватиме лише код телефона")
                                                 preferredStyle:UIAlertControllerStyleAlert];
  [alert addAction:[cls("UIAlertAction") actionWithTitle:S("Скасувати") style:UIAlertActionStyleCancel handler:nil]];
  [self retain];
  [alert addAction:[cls("UIAlertAction") actionWithTitle:S("Видалити") style:2 handler:^(id action) {
    dispatch_async(dispatch_get_global_queue(0, 0), ^{
      char line[16];
      ask_line("forget\n", line, sizeof line);
      dispatch_async(dispatch_get_main_queue(), ^{
        [result release];
        result = nil;
        [self reload];
        [self release];
      });
    });
  }]];
  [self presentViewController:alert animated:YES completion:nil];
}

- (NSInteger)numberOfSectionsInTableView:(id)tv {
  return 2;
}

- (NSInteger)tableView:(id)tv numberOfRowsInSection:(NSInteger)section {
  if (section == 0) return result ? 2 : 1;
  if (state == LINK_NONE || state == LINK_UNKNOWN) return 0;
  return state == LINK_ON && !enrolling ? 2 : 1;
}

- (id)tableView:(id)tv titleForFooterInSection:(NSInteger)section {
  if (section != 1) return nil;
  return S("Камера бачить лише числа, які описують обличчя: знімки не зберігаються. "
           "Код телефона завжди відкриває екран блокування: утримуйте палець на екрані блокування.");
}

- (id)tableView:(id)tv cellForRowAtIndexPath:(NSIndexPath*)path {
  id cell = [[[cls("UITableViewCell") alloc] initWithStyle:UITableViewCellStyleSubtitle reuseIdentifier:nil] autorelease];
  id text = [cell textLabel], detail = [cell detailTextLabel];
  [detail setTextColor:[cls("UIColor") secondaryLabelColor]];
  [detail setNumberOfLines:0];
  [text setNumberOfLines:0];
  [cell setSelectionStyle:UITableViewCellSelectionStyleNone];
  NSInteger section = [path section], row = [path row];
  if (section == 0 && row == 1) {
    [text setText:result];
    [text setFont:[cls("UIFont") systemFontOfSize:15]];
    return cell;
  }
  if (section == 0) {
    if (enrolling) {
      char line[64];
      snprintf(line, sizeof line, "Налаштування: %d з %d", kept, need);
      [text setText:S(line)];
      [detail setText:hint];
    } else if (state == LINK_ON) {
      [text setText:S("Обличчя налаштовано")];
      [detail setText:S("Екран блокування відкривається, коли фронтальна камера бачить вас")];
    } else if (state == LINK_OFF) {
      [text setText:S("Обличчя не налаштовано")];
      [detail setText:S("Налаштуйте, щоб екран блокування відкривався, коли ви дивитесь на телефон")];
    } else if (state == LINK_NONE) {
      [text setText:S("Немає зв'язку з Android")];
      [detail setText:S("Увімкніть Face ID на екрані блокування iOS у налаштуваннях Daily OS і перезапустіть iOS")];
    } else {
      [text setText:S("Перевіряю…")];
    }
    [text setFont:[cls("UIFont") boldSystemFontOfSize:17]];
    return cell;
  }
  [cell setSelectionStyle:3];
  if (row == 0) {
    [text setText:enrolling ? S("Скасувати") : state == LINK_ON ? S("Налаштувати знову") : S("Налаштувати обличчя")];
    [text setTextColor:[cls("UIColor") systemBlueColor]];
  } else {
    [text setText:S("Видалити обличчя")];
    [text setTextColor:[cls("UIColor") systemRedColor]];
  }
  return cell;
}

- (void)tableView:(id)tv didSelectRowAtIndexPath:(NSIndexPath*)path {
  [tv deselectRowAtIndexPath:path animated:YES];
  if ([path section] != 1) return;
  if ([path row] == 0) {
    if (enrolling) [self stop];
    else [self enroll];
  } else {
    [self forget];
  }
}

@end

// ---- in Settings ----

#define ROW_ID "dailyos-face"

// Whether a page of Settings is "Face ID & Passcode": its title or its specifier's name names
// Face ID (as Settings shows it in every language), or its class is the face one's.
static BOOL face_page(id vc) {
  NSString* t = [vc title];
  if (t && strstr([t UTF8String], "Face ID")) return YES;
  if ([vc respondsToSelector:@selector(specifier)]) {
    id spec = [vc specifier];
    NSString* n = spec && [spec respondsToSelector:@selector(name)] ? [spec name] : nil;
    if (n && strstr([n UTF8String], "Face ID")) return YES;
  }
  const char* name = class_getName(object_getClass(vc));
  return name && strstr(name, "Pearl") != 0;
}

static void open_face(id self, SEL cmd, id spec) {
  DailyOSFaceScreen* screen = [[DailyOSFaceScreen alloc] initWithStyle:UITableViewStyleInsetGrouped];
  [[self navigationController] pushViewController:screen animated:YES];
  [screen release];
}

static void add_rows(id vc) {
  Class list = objc_getClass("PSListController");
  Class spec = objc_getClass("PSSpecifier");
  if (!list || !spec || ![vc isKindOfClass:list] || !face_page(vc)) return;
  if (![vc respondsToSelector:@selector(specifierForID:)] ||
      ![vc respondsToSelector:@selector(insertContiguousSpecifiers:atIndex:animated:)])
    return;
  if ([vc specifierForID:S(ROW_ID)]) return;
  SEL action = @selector(dailyosFace:);
  class_addMethod(object_getClass(vc), action, (IMP)open_face, "v@:@");
  id group = [(id)spec groupSpecifierWithName:S("Обличчя через камеру")];
  [group setIdentifier:S(ROW_ID "-group")];
  [group setProperty:S("Екран блокування iOS відкривається, коли фронтальна камера бачить ваше обличчя. "
                       "Знімки не зберігаються. Утримуйте екран блокування, щоб ввести код телефона.")
              forKey:S("footerText")];
  id row = [(id)spec preferenceSpecifierNamed:S("Налаштувати обличчя") target:vc set:0 get:0 detail:0 cell:13 edit:0];
  [row setIdentifier:S(ROW_ID)];
  if ([row respondsToSelector:@selector(setButtonAction:)]) [row setButtonAction:action];
  id both[2] = {group, row};
  [vc insertContiguousSpecifiers:[cls("NSArray") arrayWithObjects:both count:2] atIndex:0 animated:NO];
}

static void (*will_appear)(id, SEL, BOOL);

static void hooked_will_appear(id self, SEL cmd, BOOL animated) {
  will_appear(self, cmd, animated);
  add_rows(self);
}

__attribute__((constructor)) static void start(void) {
  Method m = class_getInstanceMethod(objc_getClass("UIViewController"), @selector(viewWillAppear:));
  if (!m) return;
  will_appear = (void (*)(id, SEL, BOOL))method_getImplementation(m);
  method_setImplementation(m, (IMP)hooked_will_appear);
}
