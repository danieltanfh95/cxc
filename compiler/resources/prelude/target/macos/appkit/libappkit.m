// libappkit.m — Corvid FFI over AppKit. Drawing primitives + window.
//
// The Corvid binary that loads this dylib runs `[NSApp run]` instead
// of `dispatch_main()` (via `runtime_shape: RuntimeShape.main_runloop`
// on the plugin manifest). AppKit's CFRunLoop drains
// `dispatch_get_main_queue()` as part of its event pump, so atoms
// that dispatch_async to main from worker threads still run.
//
// Compile:
//   clang -dynamiclib -fobjc-arc libappkit.m -framework Cocoa \
//         -install_name @rpath/libappkit.dylib -o libappkit.dylib
//
// Threading contract:
//   * ak_prep and ak_run MUST be called on the main thread.
//   * ak_window_open + all drawing calls are safe from any thread;
//     they marshal to main via dispatch_async internally.
//   * Draws accumulate in a per-window command buffer. ak_present
//     triggers setNeedsDisplay:; drawRect: replays.
//   * Callbacks (keyDown, close) fire on main.

#import <Cocoa/Cocoa.h>
#import <QuartzCore/QuartzCore.h>

typedef enum {
    OP_CLEAR      = 0,
    OP_RECT       = 1,
    OP_ROUND_RECT = 2,
    OP_LINE       = 3,
    OP_TEXT       = 4,
    OP_IMAGE      = 5,
    OP_GRADIENT   = 6,
} AkOpKind;

@interface AkOp : NSObject {
@public
    AkOpKind kind;
    int x, y, w, h;
    int r, g, b;
    int r2, g2, b2;    // second color for gradient
    CGFloat radius;
    CGFloat alpha;
    NSString* text;
    int text_size;
    BOOL text_bold;
    NSImage* image;
    CGFloat line_thickness;
}
@end
@implementation AkOp
@end

// Global state — single-window per process. Multi-window is
// deferred; the current landing focus is the runtime-shape mechanism.
static NSWindow*              g_window   = nil;
static NSMutableArray<AkOp*>* g_pending  = nil;
static NSMutableDictionary<NSString*, NSImage*>* g_image_cache = nil;

static void (*g_key_cb)(int, const char*)   = NULL;
static void (*g_close_cb)(void)              = NULL;
static void (*g_mouse_down_cb)(int, int, int) = NULL;
static void (*g_mouse_up_cb)(int, int, int)   = NULL;
static void (*g_tick_cb)(int)                 = NULL;
static NSTimer*    g_tick_timer               = nil;
static NSTimeInterval g_tick_interval_s       = 0.016;

static void ensure_state(void) {
    if (!g_pending)     g_pending     = [NSMutableArray new];
    if (!g_image_cache) g_image_cache = [NSMutableDictionary new];
}

@interface AkView : NSView
@property (nonatomic, strong) NSMutableArray<AkOp*>* ops;
@end

@implementation AkView
- (BOOL)isFlipped { return YES; }
- (BOOL)acceptsFirstResponder { return YES; }
- (instancetype)initWithFrame:(NSRect)f {
    if ((self = [super initWithFrame:f])) {
        _ops = [NSMutableArray new];
    }
    return self;
}
- (void)drawRect:(NSRect)dirty {
    for (AkOp* op in self.ops) {
        NSColor* c1 = [NSColor colorWithSRGBRed:op->r/255.0
                                          green:op->g/255.0
                                           blue:op->b/255.0
                                          alpha:op->alpha];
        switch (op->kind) {
            case OP_CLEAR: {
                [c1 setFill];
                NSRectFill(self.bounds);
                break;
            }
            case OP_RECT: {
                [c1 setFill];
                // SourceOver respects per-op alpha so ak_rect_a blends; the
                // default NSRectFill uses Copy which would ignore alpha.
                NSRectFillUsingOperation(
                    NSMakeRect(op->x, op->y, op->w, op->h),
                    NSCompositingOperationSourceOver);
                break;
            }
            case OP_ROUND_RECT: {
                NSBezierPath* p = [NSBezierPath
                    bezierPathWithRoundedRect:NSMakeRect(op->x, op->y, op->w, op->h)
                                       xRadius:op->radius
                                       yRadius:op->radius];
                [c1 setFill];
                [p fill];
                break;
            }
            case OP_LINE: {
                NSBezierPath* p = [NSBezierPath bezierPath];
                [p setLineWidth:op->line_thickness];
                [p moveToPoint:NSMakePoint(op->x + 0.5, op->y + 0.5)];
                [p lineToPoint:NSMakePoint(op->w + 0.5, op->h + 0.5)];
                [c1 setStroke];
                [p stroke];
                break;
            }
            case OP_GRADIENT: {
                NSColor* c2 = [NSColor colorWithSRGBRed:op->r2/255.0
                                                  green:op->g2/255.0
                                                   blue:op->b2/255.0
                                                  alpha:op->alpha];
                NSGradient* gr = [[NSGradient alloc]
                    initWithStartingColor:c1 endingColor:c2];
                [gr drawInRect:NSMakeRect(op->x, op->y, op->w, op->h)
                         angle:-90];
                break;
            }
            case OP_TEXT: {
                NSFont* font = op->text_bold
                    ? [NSFont boldSystemFontOfSize:op->text_size]
                    : [NSFont systemFontOfSize:op->text_size];
                NSDictionary* attrs = @{
                    NSFontAttributeName: font,
                    NSForegroundColorAttributeName: c1,
                };
                [op->text drawAtPoint:NSMakePoint(op->x, op->y)
                       withAttributes:attrs];
                break;
            }
            case OP_IMAGE: {
                if (op->image) {
                    // Force nearest-neighbor so pixel art stays crisp.
                    [[NSGraphicsContext currentContext]
                        setImageInterpolation:NSImageInterpolationNone];
                    NSRect dst = NSMakeRect(op->x, op->y, op->w, op->h);
                    [op->image drawInRect:dst
                                 fromRect:NSZeroRect
                                operation:NSCompositingOperationSourceOver
                                 fraction:op->alpha
                           respectFlipped:YES
                                    hints:nil];
                }
                break;
            }
        }
    }
}
@end

static AkView* g_view = nil;

// Marshal a block onto main. Safe to call from any thread.
static void on_main(dispatch_block_t block) {
    if ([NSThread isMainThread]) {
        block();
    } else {
        dispatch_async(dispatch_get_main_queue(), block);
    }
}

@interface AkAppDelegate : NSObject <NSApplicationDelegate, NSWindowDelegate>
@end
@implementation AkAppDelegate
- (void)windowWillClose:(NSNotification*)n {
    if (g_close_cb) g_close_cb();
    [NSApp terminate:nil];
}
- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication*)app {
    return YES;
}
@end

@interface AkKeyView : AkView
@end
@implementation AkKeyView
// Accept clicks even when the window isn't currently key. Without this,
// the first click on an inactive window is swallowed by AppKit just to
// activate the window — any scripted test that loses/regains focus
// between clicks loses the first click of every burst. The game treats
// every click as a gameplay input, so first-mouse pass-through is the
// intended behavior.
- (BOOL)acceptsFirstMouse:(NSEvent*)e { return YES; }
- (BOOL)acceptsFirstResponder { return YES; }
- (void)keyDown:(NSEvent*)e {
    if (!g_key_cb) return;
    NSString* chars = e.charactersIgnoringModifiers ?: @"";
    g_key_cb((int)e.keyCode, chars.UTF8String);
}
- (void)mouseDown:(NSEvent*)e {
    if (!g_mouse_down_cb) return;
    NSPoint p = [self convertPoint:e.locationInWindow fromView:nil];
    g_mouse_down_cb((int)p.x, (int)p.y, (int)e.buttonNumber);
}
- (void)mouseUp:(NSEvent*)e {
    if (!g_mouse_up_cb) return;
    NSPoint p = [self convertPoint:e.locationInWindow fromView:nil];
    g_mouse_up_cb((int)p.x, (int)p.y, (int)e.buttonNumber);
}
- (void)rightMouseDown:(NSEvent*)e {
    if (!g_mouse_down_cb) return;
    NSPoint p = [self convertPoint:e.locationInWindow fromView:nil];
    g_mouse_down_cb((int)p.x, (int)p.y, (int)e.buttonNumber);
}
- (void)rightMouseUp:(NSEvent*)e {
    if (!g_mouse_up_cb) return;
    NSPoint p = [self convertPoint:e.locationInWindow fromView:nil];
    g_mouse_up_cb((int)p.x, (int)p.y, (int)e.buttonNumber);
}
@end

// Public FFI --------------------------------------------------------

void ak_prep(void) {
    on_main(^{
        ensure_state();
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
        static AkAppDelegate* d = nil;
        if (!d) { d = [AkAppDelegate new]; [NSApp setDelegate:d]; }
    });
}

int ak_window_open(int w, int h, const char* title) {
    on_main(^{
        ensure_state();
        NSRect frame = NSMakeRect(200, 200, w, h);
        NSWindowStyleMask mask = NSWindowStyleMaskTitled
                               | NSWindowStyleMaskClosable
                               | NSWindowStyleMaskResizable
                               | NSWindowStyleMaskMiniaturizable;
        g_window = [[NSWindow alloc] initWithContentRect:frame
                                               styleMask:mask
                                                 backing:NSBackingStoreBuffered
                                                   defer:NO];
        g_window.title = title
            ? [NSString stringWithUTF8String:title]
            : @"appkit";
        g_window.releasedWhenClosed = NO;
        g_window.delegate = (id<NSWindowDelegate>)[NSApp delegate];

        g_view = [[AkKeyView alloc] initWithFrame:frame];
        g_view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
        g_window.contentView = g_view;

        g_window.initialFirstResponder = g_view;
        [g_window makeFirstResponder:g_view];

        // Center on the primary (menubar) screen; NSScreen.mainScreen
        // is unreliable at launch on multi-display setups.
        NSArray<NSScreen*>* screens = [NSScreen screens];
        if (screens.count > 0) {
            NSScreen* screen = screens[0];
            NSRect sf = screen.visibleFrame;
            NSRect wf = g_window.frame;
            NSPoint origin = NSMakePoint(
                sf.origin.x + (sf.size.width  - wf.size.width)  / 2,
                sf.origin.y + (sf.size.height - wf.size.height) / 2);
            [g_window setFrameOrigin:origin];
        }
        [g_window makeKeyAndOrderFront:nil];
        [NSApp activateIgnoringOtherApps:YES];
        [g_window makeFirstResponder:g_view];
    });
    return 1;
}

void ak_clear(int r, int g, int b) {
    on_main(^{
        ensure_state();
        [g_pending removeAllObjects];
        AkOp* op = [AkOp new];
        op->kind = OP_CLEAR;
        op->r = r; op->g = g; op->b = b; op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

void ak_gradient(int x, int y, int w, int h,
                 int r1, int g1, int b1,
                 int r2, int g2, int b2) {
    on_main(^{
        ensure_state();
        AkOp* op = [AkOp new];
        op->kind = OP_GRADIENT;
        op->x = x; op->y = y; op->w = w; op->h = h;
        op->r = r1; op->g = g1; op->b = b1;
        op->r2 = r2; op->g2 = g2; op->b2 = b2;
        op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

void ak_rect(int x, int y, int w, int h, int r, int g, int b) {
    on_main(^{
        ensure_state();
        AkOp* op = [AkOp new];
        op->kind = OP_RECT;
        op->x = x; op->y = y; op->w = w; op->h = h;
        op->r = r; op->g = g; op->b = b; op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

// Alpha rect — same as ak_rect but with per-call opacity (0..255). Used for
// the fog-of-war overlay so unexplored terrain stays visible but darkened.
void ak_rect_a(int x, int y, int w, int h, int r, int g, int b, int a) {
    on_main(^{
        ensure_state();
        AkOp* op = [AkOp new];
        op->kind = OP_RECT;
        op->x = x; op->y = y; op->w = w; op->h = h;
        op->r = r; op->g = g; op->b = b;
        op->alpha = (a < 0 ? 0 : (a > 255 ? 255 : a)) / 255.0;
        [g_pending addObject:op];
    });
}

void ak_round_rect(int x, int y, int w, int h,
                   int radius, int r, int g, int b) {
    on_main(^{
        ensure_state();
        AkOp* op = [AkOp new];
        op->kind = OP_ROUND_RECT;
        op->x = x; op->y = y; op->w = w; op->h = h;
        op->radius = radius;
        op->r = r; op->g = g; op->b = b; op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

void ak_line(int x1, int y1, int x2, int y2,
             int thickness, int r, int g, int b) {
    on_main(^{
        ensure_state();
        AkOp* op = [AkOp new];
        op->kind = OP_LINE;
        op->x = x1; op->y = y1; op->w = x2; op->h = y2;
        op->line_thickness = thickness > 0 ? thickness : 1;
        op->r = r; op->g = g; op->b = b; op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

static void enqueue_text(int x, int y, const char* s, int size, BOOL bold,
                         int r, int g, int b) {
    NSString* str = s ? [NSString stringWithUTF8String:s] : @"";
    on_main(^{
        ensure_state();
        AkOp* op = [AkOp new];
        op->kind = OP_TEXT;
        op->x = x; op->y = y;
        op->text_size = size > 0 ? size : 12;
        op->text_bold = bold;
        op->text = str;
        op->r = r; op->g = g; op->b = b; op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

void ak_text(int x, int y, const char* s, int size, int r, int g, int b) {
    enqueue_text(x, y, s, size, NO, r, g, b);
}

void ak_text_bold(int x, int y, const char* s, int size, int r, int g, int b) {
    enqueue_text(x, y, s, size, YES, r, g, b);
}

// Load-cache-draw an image. Absolute paths only. Missing images
// print once and become no-ops (drawing continues past).
void ak_image(int x, int y, int w, int h, const char* path) {
    if (!path) return;
    NSString* p = [NSString stringWithUTF8String:path];
    on_main(^{
        ensure_state();
        NSImage* img = g_image_cache[p];
        if (!img) {
            img = [[NSImage alloc] initWithContentsOfFile:p];
            if (!img) {
                fprintf(stderr, "ak_image: cannot load %s\n", path);
                g_image_cache[p] = (id)[NSNull null];
                return;
            }
            g_image_cache[p] = img;
        } else if ([(id)img isKindOfClass:[NSNull class]]) {
            return;
        }
        AkOp* op = [AkOp new];
        op->kind = OP_IMAGE;
        op->x = x; op->y = y; op->w = w; op->h = h;
        op->image = img;
        op->alpha = 1.0;
        [g_pending addObject:op];
    });
}

// ak_bitmap_text: compose per-character glyph PNGs into a line of text.
// Glyph files live under <dir>/<font>_<color>_<char>.png.
//
// The lookup table carries the per-font advance (cell width) used by
// the baker in assets/bake.py. Characters outside the atlas fall back
// to a space-sized advance so the layout does not collapse.
//
// Why in C: Corvid has no cheap string iteration here, and the ak_image
// cache already lives in this translation unit. A per-char dispatch
// through FFI boundaries would be fiddly and slow.
// Cell SPRITE height from assets/glyphs/manifest.txt — the PNG tile height.
static int glyph_cell_height(const char* font) {
    if (!font) return 14;
    if (!strcmp(font, "blocks24")) return 42;
    if (!strcmp(font, "blocks16")) return 21;
    if (!strcmp(font, "blocks12")) return 16;
    if (!strcmp(font, "blocks10")) return 14;
    if (!strcmp(font, "blocks8"))  return 11;
    if (!strcmp(font, "mono16"))   return 17;
    if (!strcmp(font, "mono12"))   return 13;
    if (!strcmp(font, "mono10"))   return 11;
    if (!strcmp(font, "mono8"))    return 9;
    if (!strcmp(font, "pixel16"))  return 12;
    return 14;
}

// Cell SPRITE width — the PNG tile width (how wide to blit each glyph image).
static int glyph_cell_width(const char* font) {
    if (!font) return 10;
    if (!strcmp(font, "blocks24")) return 34;
    if (!strcmp(font, "blocks16")) return 17;
    if (!strcmp(font, "blocks12")) return 13;
    if (!strcmp(font, "blocks10")) return 12;
    if (!strcmp(font, "blocks8"))  return 9;
    if (!strcmp(font, "mono16"))   return 11;
    if (!strcmp(font, "mono12"))   return 9;
    if (!strcmp(font, "mono10"))   return 8;
    if (!strcmp(font, "mono8"))    return 6;
    if (!strcmp(font, "pixel16"))  return 9;
    return 10;
}

// Per-character ADVANCE — how far x moves after drawing this char. Kenney
// Blocks has two intrinsic widths at every size: 12 (wide, M/W only) and 9
// (narrow, everything else) at 12px, and 16/12 at 16px. For a tight Phase 5
// reading, advance by the narrow width + 1px for narrow chars and the wide
// width + 1px for M/W. Mono family is already monospace; return cell width.
static int glyph_advance(const char* font, char c) {
    if (!font) return 10;
    int wide = 0, narrow = 0;
    if      (!strcmp(font, "blocks24")) { wide = 26; narrow = 20; }
    else if (!strcmp(font, "blocks16")) { wide = 13; narrow = 10; }
    else if (!strcmp(font, "blocks12")) { wide = 10; narrow =  8; }
    else if (!strcmp(font, "blocks10")) { wide =  9; narrow =  7; }
    else if (!strcmp(font, "blocks8"))  { wide =  7; narrow =  5; }
    else if (!strcmp(font, "pixel16"))  { wide =  9; narrow =  7; }
    else if (!strcmp(font, "mono16"))   { wide = 10; narrow = 10; }
    else if (!strcmp(font, "mono12"))   { wide =  8; narrow =  8; }
    else if (!strcmp(font, "mono10"))   { wide =  7; narrow =  7; }
    else if (!strcmp(font, "mono8"))    { wide =  5; narrow =  5; }
    else return glyph_cell_width(font);
    if (c == 'M' || c == 'W') return wide;
    if (c == ' ') return narrow - 2;   // tighter space
    return narrow;
}

static const char* glyph_safe_name(char c) {
    // Match assets/bake.py safe_name() for filesystem-safe char tokens.
    static char buf[4];
    switch (c) {
        case ' ': return "sp";
        case '/': return "sl";
        case '.': return "dot";
        case ':': return "cl";
        case '-': return "ds";
        case '+': return "pl";
        case '%': return "pc";
        case '*': return "st";
        default:
            buf[0] = c; buf[1] = '\0'; return buf;
    }
}

void ak_bitmap_text(int x, int y, const char* s, const char* font,
                    const char* color, const char* dir) {
    if (!s || !font || !color || !dir) return;
    NSString* nsdir   = [NSString stringWithUTF8String:dir];
    NSString* nsfont  = [NSString stringWithUTF8String:font];
    NSString* nscolor = [NSString stringWithUTF8String:color];
    NSString* text    = [NSString stringWithUTF8String:s];
    int cell_w = glyph_cell_width(font);
    int cell_h = glyph_cell_height(font);
    // Copy out the chars first so the main-thread block captures a
    // snapshot. NSString chars are UTF-16; this HUD only emits ASCII.
    NSUInteger n = text.length;
    char* chars = (char*)malloc(n + 1);
    if (!chars) return;
    for (NSUInteger i = 0; i < n; i++) {
        unichar u = [text characterAtIndex:i];
        chars[i] = (u >= 32 && u < 127) ? (char)u : ' ';
    }
    chars[n] = '\0';
    on_main(^{
        ensure_state();
        int cx = x;
        for (NSUInteger i = 0; i < n; i++) {
            char c = chars[i];
            if (c >= 'a' && c <= 'z') c = c - 'a' + 'A';   // atlas is upper
            int adv = glyph_advance(font, c);
            const char* token = glyph_safe_name(c);
            NSString* path = [NSString stringWithFormat:@"%@/%@_%@_%s.png",
                              nsdir, nsfont, nscolor, token];
            NSImage* img = g_image_cache[path];
            if (!img) {
                img = [[NSImage alloc] initWithContentsOfFile:path];
                if (!img) {
                    g_image_cache[path] = (id)[NSNull null];
                } else {
                    g_image_cache[path] = img;
                }
            }
            if (![img isKindOfClass:[NSImage class]]) {
                cx += adv;
                continue;
            }
            AkOp* op = [AkOp new];
            op->kind = OP_IMAGE;
            op->x = cx;
            op->y = y;
            op->w = cell_w;
            op->h = cell_h;
            op->image = img;
            op->alpha = 1.0;
            [g_pending addObject:op];
            cx += adv;
        }
        free(chars);
    });
    // cell_h referenced to suppress unused warning when no draws happen.
    (void)cell_h;
}

void ak_present(void) {
    on_main(^{
        if (!g_view) return;
        g_view.ops = [g_pending mutableCopy];
        [g_view setNeedsDisplay:YES];
    });
}

// Pacing primitive. Force the pending draws to render synchronously then
// wait `ms` milliseconds. Earlier version used a bare usleep on main which
// froze NSEvent processing for every tick, so mouse clicks never landed.
// Current version pumps NSEvents during the wait via nextEventMatchingMask
// so input reaches the view. The pump may also drain dispatched sim ticks
// off the main queue, which would recurse into ak_sleep; a depth guard
// catches that and falls back to usleep on the inner call so the stack
// stays bounded. Off-main just usleeps.
static int g_ak_sleep_depth = 0;

int ak_sleep(int ms) {
    if (ms <= 0) return 0;
    if ([NSThread isMainThread] && g_view) {
        // Force drawRect to run now, then commit the CA transaction so the
        // backing layer gets to screen before we wait. displayIfNeeded alone
        // left the surface blank mid-sim — the view's needsDisplay flag was
        // getting coalesced across many ak_present calls.
        [g_view display];
        [CATransaction flush];

        if (g_ak_sleep_depth > 0) {
            // Recursive ak_sleep via a dispatched sim tick. Just block;
            // the outer pump is already servicing events.
            usleep((useconds_t)ms * 1000);
            return 0;
        }
        g_ak_sleep_depth++;
        NSDate* until = [NSDate dateWithTimeIntervalSinceNow:(ms / 1000.0)];
        while ([until timeIntervalSinceNow] > 0) {
            NSEvent* event = [NSApp nextEventMatchingMask:NSEventMaskAny
                                                untilDate:until
                                                   inMode:NSDefaultRunLoopMode
                                                  dequeue:YES];
            if (!event) break;
            [NSApp sendEvent:event];
        }
        g_ak_sleep_depth--;
        return 0;
    }
    usleep((useconds_t)ms * 1000);
    return 0;
}

int ak_run(void) {
    if (![NSThread isMainThread]) {
        fprintf(stderr, "ak_run: called off-main; refusing\n");
        return -1;
    }
    [NSApp run];
    return 0;
}

void ak_quit(void) {
    on_main(^{ [NSApp terminate:nil]; });
}

void ak_subscribe_key(void (*cb)(int, const char*)) {
    g_key_cb = cb;
}

void ak_subscribe_close(void (*cb)(void)) {
    g_close_cb = cb;
}

void ak_subscribe_mouse_down(void (*cb)(int, int, int)) {
    g_mouse_down_cb = cb;
}

void ak_subscribe_mouse_up(void (*cb)(int, int, int)) {
    g_mouse_up_cb = cb;
}

static void start_tick_timer(void) {
    if (g_tick_timer) {
        [g_tick_timer invalidate];
        g_tick_timer = nil;
    }
    if (!g_tick_cb) return;
    __block NSDate* last = [NSDate date];
    g_tick_timer = [NSTimer scheduledTimerWithTimeInterval:g_tick_interval_s
                                                   repeats:YES
                                                     block:^(NSTimer* t) {
        if (!g_tick_cb) return;
        NSDate* now = [NSDate date];
        int dt_ms = (int)([now timeIntervalSinceDate:last] * 1000.0);
        last = now;
        g_tick_cb(dt_ms);
    }];
    [[NSRunLoop mainRunLoop] addTimer:g_tick_timer
                              forMode:NSRunLoopCommonModes];
}

// Subscribe a tick callback. Fires at `g_tick_interval_s`-second
// cadence (default 16ms; adjust via ak_set_tick_interval). The
// callback receives dt_ms since the previous tick, so the consumer's
// time step is independent of the configured interval.
void ak_tick(void (*cb)(int)) {
    g_tick_cb = cb;
    on_main(^{ start_tick_timer(); });
}

int ak_set_tick_interval(int ms) {
    if (ms <= 0) return 0;
    g_tick_interval_s = ms / 1000.0;
    on_main(^{
        if (g_tick_cb) start_tick_timer();
    });
    return 1;
}
