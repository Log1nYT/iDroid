// SPDX-License-Identifier: GPL-3.0-or-later

// What guest/sms uses of iOS's Objective-C runtime and frameworks, declared here so that it
// builds on Linux without Apple's SDK (scripts/build-sms-linux.sh), as guest/calls does. Names
// and signatures are those of Apple's public API documentation (Foundation, UIKit,
// UserNotifications); nothing here is copied from Apple's headers. Classes are looked up at
// run time (cls), except UITableViewController, which the app's screens are made of.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef bool BOOL;
#define YES ((BOOL)1)
#define NO ((BOOL)0)
#define nil ((id)0)
typedef long NSInteger;
typedef unsigned long NSUInteger;
typedef double CGFloat;
typedef struct { CGFloat x, y; } CGPoint;
typedef struct { CGFloat width, height; } CGSize;
typedef struct { CGPoint origin; CGSize size; } CGRect;
typedef struct objc_class* Class;
typedef struct objc_object* id;
typedef struct objc_selector* SEL;
typedef void* dispatch_queue_t;

extern Class objc_getClass(const char*);
extern void* dlopen(const char*, int);
#define RTLD_NOW 2
static inline id cls(const char* name) { return (id)objc_getClass(name); }

extern dispatch_queue_t dispatch_get_global_queue(long, unsigned long);
extern struct dispatch_queue_s _dispatch_main_q;
#define dispatch_get_main_queue() ((dispatch_queue_t)&_dispatch_main_q)
extern void dispatch_async(dispatch_queue_t, void (^)(void));
extern void dispatch_main(void) __attribute__((noreturn));

@class NSString, NSError, NSArray, NSDictionary, UITableView, NSIndexPath;

__attribute__((objc_root_class))
@interface NSObject {
  Class isa;
}
+ (id)alloc;
+ (id)new;
- (id)init;
- (id)retain;
- (oneway void)release;
- (id)autorelease;
- (BOOL)respondsToSelector:(SEL)sel;
- (id)valueForKey:(NSString*)key;
- (id)objectForKey:(id)key;
@end

@interface NSString : NSObject
+ (id)stringWithUTF8String:(const char*)s;
- (const char*)UTF8String;
- (NSUInteger)length;
@end
@interface NSArray : NSObject
+ (id)arrayWithObjects:(const id*)objects count:(NSUInteger)n;
- (NSUInteger)count;
- (id)objectAtIndex:(NSUInteger)i;
- (id)firstObject;
- (id)lastObject;
@end
@interface NSMutableArray : NSArray
+ (id)array;
- (void)addObject:(id)o;
@end
@interface NSDictionary : NSObject
+ (id)dictionaryWithObjects:(const id*)objects forKeys:(const id*)keys count:(NSUInteger)n;
@end
@interface NSError : NSObject
- (NSInteger)code;
@end
@interface NSIndexPath : NSObject
+ (id)indexPathForRow:(NSInteger)row inSection:(NSInteger)section;
- (NSInteger)row;
@end
extern void NSLog(NSString* format, ...);

// UIKit
@interface UIResponder : NSObject
@end
@interface UIViewController : UIResponder
- (id)navigationItem;
- (id)navigationController;
- (void)setTitle:(NSString*)title;
- (void)presentViewController:(id)vc animated:(BOOL)animated completion:(void (^)(void))completion;
- (void)viewDidLoad;
- (void)viewWillAppear:(BOOL)animated;
- (void)viewWillDisappear:(BOOL)animated;
@end
@interface UITableViewController : UIViewController
- (id)initWithStyle:(NSInteger)style;
- (UITableView*)tableView;
@end
@interface UITableView : NSObject
- (id)dequeueReusableCellWithIdentifier:(NSString*)ident;
- (void)reloadData;
- (void)setRowHeight:(CGFloat)h;
- (void)setEstimatedRowHeight:(CGFloat)h;
- (void)setSeparatorStyle:(NSInteger)style;
- (void)deselectRowAtIndexPath:(NSIndexPath*)path animated:(BOOL)animated;
- (void)scrollToRowAtIndexPath:(NSIndexPath*)path atScrollPosition:(NSInteger)position animated:(BOOL)animated;
- (void)setTableFooterView:(id)view;
@end
@interface UITableViewCell : NSObject
- (id)initWithStyle:(NSInteger)style reuseIdentifier:(NSString*)ident;
- (id)textLabel;
- (id)detailTextLabel;
- (void)setAccessoryType:(NSInteger)type;
- (void)setSelectionStyle:(NSInteger)style;
@end
@interface UILabel : NSObject
- (void)setText:(NSString*)text;
- (void)setNumberOfLines:(NSInteger)n;
- (void)setTextAlignment:(NSInteger)a;
- (void)setTextColor:(id)color;
- (void)setFont:(id)font;
@end
@interface UIColor : NSObject
+ (id)secondaryLabelColor;
+ (id)labelColor;
+ (id)systemBlueColor;
@end
@interface UIFont : NSObject
+ (id)boldSystemFontOfSize:(CGFloat)size;
+ (id)systemFontOfSize:(CGFloat)size;
@end
@interface UIScreen : NSObject
+ (id)mainScreen;
- (CGRect)bounds;
@end
@interface UIWindow : NSObject
- (id)initWithFrame:(CGRect)frame;
- (void)setRootViewController:(id)vc;
- (void)makeKeyAndVisible;
@end
@interface UINavigationController : UIViewController
- (id)initWithRootViewController:(id)vc;
- (void)pushViewController:(id)vc animated:(BOOL)animated;
- (void)setPrefersLargeTitles:(BOOL)on;
- (id)navigationBar;
@end
@interface UINavigationItem : NSObject
- (void)setRightBarButtonItem:(id)item;
- (void)setLargeTitleDisplayMode:(NSInteger)mode;
@end
@interface UIBarButtonItem : NSObject
- (id)initWithBarButtonSystemItem:(NSInteger)item target:(id)target action:(SEL)action;
@end
@interface UIAlertController : UIViewController
+ (id)alertControllerWithTitle:(NSString*)title message:(NSString*)message preferredStyle:(NSInteger)style;
- (void)addTextFieldWithConfigurationHandler:(void (^)(id field))handler;
- (NSArray*)textFields;
- (void)addAction:(id)action;
@end
@interface UIAlertAction : NSObject
+ (id)actionWithTitle:(NSString*)title style:(NSInteger)style handler:(void (^)(id action))handler;
@end
@interface UITextField : NSObject
- (NSString*)text;
- (void)setText:(NSString*)text;
- (void)setPlaceholder:(NSString*)text;
- (void)setKeyboardType:(NSInteger)type;
@end
@interface UIApplication : NSObject
+ (id)sharedApplication;
@end
extern int UIApplicationMain(int argc, char* argv[], NSString* principal, NSString* delegate);
enum {
  UITableViewStylePlain = 0, UITableViewStyleInsetGrouped = 2,
  UITableViewCellStyleSubtitle = 3, UITableViewCellAccessoryDisclosureIndicator = 1,
  UITableViewCellSelectionStyleNone = 0, UITableViewCellSeparatorStyleNone = 0,
  UITableViewScrollPositionBottom = 3,
  UIBarButtonSystemItemCompose = 7,
  UIAlertControllerStyleAlert = 1, UIAlertActionStyleDefault = 0, UIAlertActionStyleCancel = 1,
  NSTextAlignmentLeft = 0, NSTextAlignmentRight = 2,
  UIKeyboardTypePhonePad = 5,
};

// UserNotifications
@interface UNUserNotificationCenter : NSObject
+ (id)currentNotificationCenter;
- (id)initWithBundleIdentifier:(NSString*)bundle;
- (void)requestAuthorizationWithOptions:(NSUInteger)options completionHandler:(void (^)(BOOL granted, NSError* e))handler;
- (void)addNotificationRequest:(id)request withCompletionHandler:(void (^)(NSError* e))handler;
@end
@interface UNMutableNotificationContent : NSObject
- (void)setTitle:(NSString*)s;
- (void)setBody:(NSString*)s;
- (void)setThreadIdentifier:(NSString*)s;
- (void)setSound:(id)sound;
- (void)setUserInfo:(NSDictionary*)info;
@end
@interface UNNotificationSound : NSObject
+ (id)defaultSound;
@end
@interface UNNotificationRequest : NSObject
+ (id)requestWithIdentifier:(NSString*)ident content:(id)content trigger:(id)trigger;
@end
enum { UNAuthorizationOptionBadge = 1, UNAuthorizationOptionSound = 2, UNAuthorizationOptionAlert = 4 };
