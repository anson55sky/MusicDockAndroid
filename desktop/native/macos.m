// AppKit / WebKit 的原生桥。业务、数据库、音频读写、服务器均在 Rust 侧。
#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>

extern char *md_tags(const char *);
extern char *md_playlist(const char *, const char *);
extern void md_free(char *);

static NSWindow *makeWindow(NSString *title, CGFloat width, CGFloat height, BOOL player) {
    NSWindowStyleMask style = NSWindowStyleMaskTitled | NSWindowStyleMaskClosable | NSWindowStyleMaskResizable | NSWindowStyleMaskMiniaturizable;
    if (player) style |= NSWindowStyleMaskFullSizeContentView;
    NSWindow *w = [[NSWindow alloc] initWithContentRect:NSMakeRect(0,0,width,height) styleMask:style backing:NSBackingStoreBuffered defer:NO];
    w.title=title;
    w.releasedWhenClosed=NO;
    w.minSize=player ? NSMakeSize(800,585) : NSMakeSize(740,520);
    w.backgroundColor=[NSColor colorWithSRGBRed:.035 green:.04 blue:.062 alpha:1];
    w.appearance=[NSAppearance appearanceNamed:NSAppearanceNameDarkAqua];
    if (player) {
        w.titleVisibility=NSWindowTitleHidden;
        w.titlebarAppearsTransparent=YES;
    }
    [w center];
    return w;
}
static void fill(NSView *view,NSView *parent) {
    view.frame=parent.bounds;
    view.autoresizingMask=NSViewWidthSizable|NSViewHeightSizable;
    [parent addSubview:view];
}

@interface PickerView: WKWebView
@property(copy) NSDictionary<NSString *,NSURL *> *picked;
@end
@implementation PickerView
- (void)remember:(NSArray<NSURL *> *)files {
    NSMutableDictionary *map=[NSMutableDictionary dictionary];
    for(NSURL *url in files) if(url.isFileURL) {
        NSNumber *size=nil;
        [url getResourceValue:&size forKey:NSURLFileSizeKey error:nil];
        if(size) map[[NSString stringWithFormat:@"%@:%@",url.lastPathComponent.precomposedStringWithCanonicalMapping,size]]=url;
    }
    if(map.count) self.picked=map;
}
- (BOOL)performDragOperation:(id<NSDraggingInfo>)sender {
    NSArray *files=[sender.draggingPasteboard readObjectsForClasses:@[NSURL.class] options:@{NSPasteboardURLReadingFileURLsOnlyKey:@YES}];
    if([super performDragOperation:sender]){[self remember:files];return YES;}
    return NO;
}
@end

static WKWebsiteDataStore *store(NSString *key) {
    NSArray *sites=@[@"netease",@"kuwo",@"qq",@"kugou",@"5sing"];
    NSUInteger n=[sites indexOfObject:key];
    if(n==NSNotFound) return WKWebsiteDataStore.nonPersistentDataStore;
    NSString *uuid=[NSString stringWithFormat:@"C139F301-B2AC-46C7-9AA0-032442A9E30%lu",(unsigned long)n];
    return [WKWebsiteDataStore dataStoreForIdentifier:[[NSUUID alloc] initWithUUIDString:uuid]];
}

@interface Account:NSObject <WKNavigationDelegate,WKUIDelegate,NSWindowDelegate>
@property(copy) NSString *key;
@property(copy) NSDictionary *site;
@property(strong) NSWindow *window;
@property(strong) WKWebView *page;
@property(strong) NSMutableArray<NSWindow *> *children;
@property(strong) NSButton *back,*take;
@property(strong) NSTextField *status;
@property(copy) void (^onClose)(NSString *);
@property BOOL scan;
@end
@implementation Account
- (BOOL)allowed:(NSURL *)url {
    if(![url.scheme.lowercaseString isEqual:@"https"] || url.user || url.password || (url.port && url.port.intValue!=443)) return NO;
    NSArray *hosts=[self.site[@"hosts"] arrayByAddingObjectsFromArray:@[@"open.weixin.qq.com",@"graph.qq.com",@"ptlogin2.qq.com",@"oauth.weibo.com"]];
    for(NSString *h in hosts) if([url.host.lowercaseString isEqual:h] || [url.host.lowercaseString hasSuffix:[@"." stringByAppendingString:h]]) return YES;
    return NO;
}
- (NSString *)canonical {
    NSURL *url=self.page.URL;
    if(![self allowed:url]) return nil;
    char *raw=md_playlist(url.absoluteString.UTF8String,self.key.UTF8String);
    if(!raw) return nil;
    NSString *result=[NSString stringWithUTF8String:raw];
    md_free(raw);return result;
}
- (void)refresh {
    NSString *tip=[self.key isEqual:@"kuwo"] ? @"请阅读协议，再选微信或 QQ 扫码" :
        [self.key isEqual:@"qq"] ? @"请用手机 QQ 或微信扫码" : [NSString stringWithFormat:@"请用%@ App 扫码",self.site[@"name"]];
    self.status.stringValue=[NSString stringWithFormat:@"%@  ·  %@",self.page.URL.host ?: @"",tip];
    self.take.enabled=[self canonical]!=nil;
    self.back.enabled=self.page.canGoBack;
}
- (void)observeValueForKeyPath:(NSString *)keyPath ofObject:(id)object change:(NSDictionary *)change context:(void *)context {
    [self refresh];
}
- (void)open:(BOOL)scan {
    self.scan=scan;
    [self.page loadRequest:[NSURLRequest requestWithURL:[NSURL URLWithString:self.site[@"url"]]]];
    [self.window makeKeyAndOrderFront:nil];
}
- (void)action:(NSButton *)button {
    switch(button.tag) {
        case 0:[self.page goBack];break;
        case 1:[self.page reload];break;
        case 2:[self open:NO];break;
        case 3:[self open:YES];break;
        case 4:{NSString *url=[self canonical];if(url){self.onClose(url);[self.window close];}break;}
        case 5:[self.window close];break;
    }
}
- (void)show {
    self.window=makeWindow([self.site[@"name"] stringByAppendingString:@" · 拾音"],1100,770,NO);
    self.window.delegate=self;
    self.children=[NSMutableArray array];
    NSView *root=self.window.contentView;
    WKWebViewConfiguration *config=[WKWebViewConfiguration new];
    config.websiteDataStore=store(self.key);
    self.page=[[WKWebView alloc] initWithFrame:NSZeroRect configuration:config];
    self.page.navigationDelegate=self;self.page.UIDelegate=self;
    fill(self.page,root);
    self.page.frame=NSMakeRect(0,0,root.bounds.size.width,root.bounds.size.height-56);
    NSStackView *bar=[[NSStackView alloc] initWithFrame:NSMakeRect(15,root.bounds.size.height-56,root.bounds.size.width-30,56)];
    bar.orientation=NSUserInterfaceLayoutOrientationHorizontal;
    bar.autoresizingMask=NSViewWidthSizable|NSViewMinYMargin;
    [root addSubview:bar];
    NSArray *titles=@[@"后退",@"刷新",@"首页",@"重新扫码",@"导入当前歌单",@"回到拾音"];
    for(NSInteger i=0;i<6;i++){
        NSButton *b=[NSButton buttonWithTitle:titles[i] target:self action:@selector(action:)];
        b.tag=i;
        if(i==0)self.back=b;
        if(i==4){
            self.status=[NSTextField labelWithString:@""];
            self.status.lineBreakMode=NSLineBreakByTruncatingTail;
            [self.status setContentCompressionResistancePriority:200 forOrientation:NSLayoutConstraintOrientationHorizontal];
            [self.status setContentHuggingPriority:100 forOrientation:NSLayoutConstraintOrientationHorizontal];
            [bar addArrangedSubview:self.status];
            self.take=b;b.hidden=![@[@"netease",@"kuwo",@"qq"] containsObject:self.key];
        }
        [bar addArrangedSubview:b];
    }
    [self.page addObserver:self forKeyPath:@"URL" options:NSKeyValueObservingOptionInitial context:nil];
    [self open:YES];
}
- (void)webView:(WKWebView *)view decidePolicyForNavigationAction:(WKNavigationAction *)action decisionHandler:(void (^)(WKNavigationActionPolicy))handler {
    NSURL *url=action.request.URL;
    BOOL allowed=(action.targetFrame && !action.targetFrame.isMainFrame) || [self allowed:url] || [url.absoluteString isEqual:@"about:blank"];
    handler(allowed?WKNavigationActionPolicyAllow:WKNavigationActionPolicyCancel);
}
- (void)webView:(WKWebView *)view decidePolicyForNavigationResponse:(WKNavigationResponse *)response decisionHandler:(void (^)(WKNavigationResponsePolicy))handler {
    handler(!response.isForMainFrame || [self allowed:response.response.URL] ? WKNavigationResponsePolicyAllow : WKNavigationResponsePolicyCancel);
}
- (WKWebView *)webView:(WKWebView *)web createWebViewWithConfiguration:(WKWebViewConfiguration *)config forNavigationAction:(WKNavigationAction *)action windowFeatures:(WKWindowFeatures *)features {
    if(action.targetFrame || (![self allowed:action.request.URL] && ![action.request.URL.absoluteString isEqual:@"about:blank"]))return nil;
    NSWindow *win=makeWindow(self.window.title,820,650,NO);
    WKWebView *page=[[WKWebView alloc] initWithFrame:NSZeroRect configuration:config];
    page.navigationDelegate=self;page.UIDelegate=self;
    fill(page,win.contentView);win.delegate=self;
    [self.children addObject:win];[win makeKeyAndOrderFront:nil];return page;
}
- (void)webViewDidClose:(WKWebView *)view{if(view!=self.page)[view.window close];}
- (void)webView:(WKWebView *)view requestMediaCapturePermissionForOrigin:(WKSecurityOrigin *)origin initiatedByFrame:(WKFrameInfo *)frame type:(WKMediaCaptureType)type decisionHandler:(void (^)(WKPermissionDecision))handler {handler(WKPermissionDecisionDeny);}
- (void)webView:(WKWebView *)view didFinishNavigation:(WKNavigation *)navigation {
    if(view!=self.page)return;
    [self refresh];
    if(!self.scan || ![view.URL.host isEqual:[NSURL URLWithString:self.site[@"url"]].host])return;
    self.scan=NO;
    [view callAsyncJavaScript:@"for(let i=0;i<26;i++){await new Promise(r=>setTimeout(r,i?230:550));if(location.origin!==new URL(home).origin)return;const a=[...document.querySelectorAll(selector)].find(el=>el.getBoundingClientRect().width && /^登\\s*[录陆]$/.test(el.innerText.trim()));if(a){a.click();return;}}"
        arguments:@{@"selector":self.site[@"selector"],@"home":self.site[@"url"]} inFrame:nil inContentWorld:WKContentWorld.defaultClientWorld completionHandler:nil];
}
- (void)webView:(WKWebView *)view didFailProvisionalNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    if(view==self.page && error.code!=NSURLErrorCancelled)self.status.stringValue=@"官网加载失败，请刷新重试";
}
- (void)windowWillClose:(NSNotification *)notification {
    if(notification.object!=self.window){[self.children removeObject:notification.object];return;}
    [self.page removeObserver:self forKeyPath:@"URL"];
    for(NSWindow *w in self.children.copy)[w close];
    [self.page stopLoading];self.onClose(nil);
}
@end

@interface Player:NSObject<NSApplicationDelegate,NSWindowDelegate,WKUIDelegate,WKNavigationDelegate,WKScriptMessageHandlerWithReply,WKDownloadDelegate>
@property(strong) NSURL *root;
@property(strong) NSDictionary *sites;
@property(strong) NSWindow *window;
@property(strong) PickerView *page;
@property(strong) NSMutableDictionary<NSString *,Account *> *accounts;
@end
@implementation Player
- (void)applicationDidFinishLaunching:(NSNotification *)n {
    self.accounts=[NSMutableDictionary dictionary];
    self.window=makeWindow(@"拾音",1280,820,YES);
    self.window.delegate=self;
    WKWebViewConfiguration *config=[WKWebViewConfiguration new];
    config.mediaTypesRequiringUserActionForPlayback=WKAudiovisualMediaTypeNone;
    [config.userContentController addScriptMessageHandlerWithReply:self contentWorld:WKContentWorld.pageWorld name:@"dock"];
    NSString *bridge=@"(()=>{const call=(action,key)=>window.webkit.messageHandlers.dock.postMessage({action,key});"
        "window.musicDock=Object.freeze({mac:true,tags:file=>call('tags',file.name.normalize('NFC')+':'+file.size),"
        "open:key=>call('open',key),clear:key=>call('clear',key),pickFolder:()=>call('pickFolder',''),onPlaylist:fn=>window.addEventListener('mdPlaylist',e=>fn(e.detail))});"
        "document.addEventListener('mousedown',e=>{if(e.isTrusted && e.button===0 && e.target.closest('.topbar') && !e.target.closest('button,a,input'))call('drag','')});})();";
    [config.userContentController addUserScript:[[WKUserScript alloc] initWithSource:bridge injectionTime:WKUserScriptInjectionTimeAtDocumentStart forMainFrameOnly:YES]];
    self.page=[[PickerView alloc] initWithFrame:NSZeroRect configuration:config];
    self.page.navigationDelegate=self;self.page.UIDelegate=self;
    self.page.underPageBackgroundColor=self.window.backgroundColor;
    fill(self.page,self.window.contentView);
    [self.page loadRequest:[NSURLRequest requestWithURL:self.root]];
    [self.window makeKeyAndOrderFront:nil];
    [NSApp activateIgnoringOtherApps:YES];
}
- (void)windowWillClose:(NSNotification *)note {
    if(note.object==self.window) {
        for(Account *account in self.accounts.allValues) [account.window close];
        [self.page.configuration.userContentController removeScriptMessageHandlerForName:@"dock" contentWorld:WKContentWorld.pageWorld];
    }
}
- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication *)app{return YES;}
- (BOOL)local:(NSURL *)url {
    return [url.scheme isEqual:self.root.scheme] && [url.host isEqual:self.root.host] && [url.port isEqual:self.root.port] && [url.path isEqual:self.root.path];
}
- (void)webView:(WKWebView *)view decidePolicyForNavigationAction:(WKNavigationAction *)action decisionHandler:(void (^)(WKNavigationActionPolicy))handler {
    NSURL *url=action.request.URL;
    if(action.shouldPerformDownload && ([url.scheme isEqual:@"blob"] || [url.absoluteString hasPrefix:self.root.absoluteString])){
        handler(WKNavigationActionPolicyDownload);return;
    }
    handler([self local:url] ? WKNavigationActionPolicyAllow : WKNavigationActionPolicyCancel);
}
- (void)webView:(WKWebView *)webView navigationAction:(WKNavigationAction *)action didBecomeDownload:(WKDownload *)download {download.delegate=self;}
- (void)download:(WKDownload *)download decideDestinationUsingResponse:(NSURLResponse *)response suggestedFilename:(NSString *)name completionHandler:(void (^)(NSURL *))handler {
    NSSavePanel *panel=[NSSavePanel savePanel];
    panel.nameFieldStringValue=name.lastPathComponent;
    [panel beginSheetModalForWindow:self.window completionHandler:^(NSModalResponse result){handler(result==NSModalResponseOK?panel.URL:nil);}];
}
- (void)webView:(WKWebView *)web runOpenPanelWithParameters:(WKOpenPanelParameters *)params initiatedByFrame:(WKFrameInfo *)frame completionHandler:(void (^)(NSArray<NSURL *> *))handler {
    NSOpenPanel *panel=[NSOpenPanel openPanel];
    panel.allowsMultipleSelection=params.allowsMultipleSelection;
    panel.canChooseDirectories=NO;
    [panel beginSheetModalForWindow:self.window completionHandler:^(NSModalResponse response){
        if(response!=NSModalResponseOK){handler(nil);return;}
        [self.page remember:panel.URLs];handler(panel.URLs);
    }];
}
- (void)userContentController:(WKUserContentController *)uc didReceiveScriptMessage:(WKScriptMessage *)msg replyHandler:(void (^)(id,NSString *))reply {
    if(!msg.frameInfo.isMainFrame || msg.webView!=self.page || ![self local:msg.frameInfo.request.URL]|| ![msg.body isKindOfClass:NSDictionary.class]){reply(nil,@"非法窗口");return;}
    NSString *action=msg.body[@"action"], *key=msg.body[@"key"];
    if(![key isKindOfClass:NSString.class]){reply(nil,@"无效参数");return;}
    if([action isEqual:@"drag"]){
        NSEvent *e=NSApp.currentEvent;
        if(e.type==NSEventTypeLeftMouseDown || e.type==NSEventTypeLeftMouseDragged)[self.window performWindowDragWithEvent:e];
        reply(@YES,nil);return;
    }
    if([action isEqual:@"tags"]){
        NSURL *url=self.page.picked[key];
        if(!url){reply(@{},nil);return;}
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0),^{
            char *raw=md_tags(url.fileSystemRepresentation);
            NSData *data=[NSData dataWithBytesNoCopy:raw length:strlen(raw) freeWhenDone:NO];
            id result=[NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
            md_free(raw);
            dispatch_async(dispatch_get_main_queue(),^{reply(result ?: @{},nil);});
        });return;
    }
    if([action isEqual:@"pickFolder"]){
        NSOpenPanel *panel=[NSOpenPanel openPanel];
        panel.canChooseDirectories=YES;panel.canChooseFiles=NO;panel.allowsMultipleSelection=NO;
        [panel beginSheetModalForWindow:self.window completionHandler:^(NSModalResponse result){
            reply(result==NSModalResponseOK ? panel.URL.path : nil, nil);
        }];
        return;
    }
    NSDictionary *site=self.sites[key];
    if(!site){reply(nil,@"未知平台");return;}
    Account *acc=self.accounts[key];
    if([action isEqual:@"clear"]){
        [acc.window close];
        WKWebsiteDataStore *data=store(key);
        [data removeDataOfTypes:WKWebsiteDataStore.allWebsiteDataTypes modifiedSince:NSDate.distantPast completionHandler:^{reply(@YES,nil);}];return;
    }
    if(![action isEqual:@"open"]){reply(nil,@"未知操作");return;}
    if(acc){[acc open:YES];reply(@YES,nil);return;}
    acc=[Account new];acc.key=key;acc.site=site;
    __weak Player *controller=self;
    acc.onClose=^(NSString *url){
        if(!url){[controller.accounts removeObjectForKey:key];return;}
        [controller.window makeKeyAndOrderFront:nil];
        [controller.page callAsyncJavaScript:@"window.dispatchEvent(new CustomEvent('mdPlaylist',{detail:url}))" arguments:@{@"url":url} inFrame:nil inContentWorld:WKContentWorld.pageWorld completionHandler:nil];
    };
    self.accounts[key]=acc;[acc show];reply(@YES,nil);
}
- (void)webViewWebContentProcessDidTerminate:(WKWebView *)view {
    [view loadRequest:[NSURLRequest requestWithURL:self.root]];
}
@end

static void menu(void) {
    NSMenu *bar=[NSMenu new];
    NSMenu *app=[[NSMenu alloc] initWithTitle:@"拾音"];
    [app addItemWithTitle:@"隐藏拾音" action:@selector(hide:) keyEquivalent:@"h"];
    [app addItemWithTitle:@"退出拾音" action:@selector(terminate:) keyEquivalent:@"q"];
    NSMenu *edit=[[NSMenu alloc] initWithTitle:@"编辑"];
    [edit addItemWithTitle:@"撤销" action:@selector(undo:) keyEquivalent:@"z"];
    [edit addItemWithTitle:@"剪切" action:@selector(cut:) keyEquivalent:@"x"];
    [edit addItemWithTitle:@"复制" action:@selector(copy:) keyEquivalent:@"c"];
    [edit addItemWithTitle:@"粘贴" action:@selector(paste:) keyEquivalent:@"v"];
    [edit addItemWithTitle:@"全选" action:@selector(selectAll:) keyEquivalent:@"a"];
    NSMenu *win=[[NSMenu alloc] initWithTitle:@"窗口"];
    [win addItemWithTitle:@"最小化" action:@selector(performMiniaturize:) keyEquivalent:@"m"];
    [win addItemWithTitle:@"关闭窗口" action:@selector(performClose:) keyEquivalent:@"w"];
    for(NSMenu *m in @[app,edit,win]){NSMenuItem *item=[NSMenuItem new];item.submenu=m;[bar addItem:item];}
    NSApp.mainMenu=bar;NSApp.windowsMenu=win;
}
void musicdock_run(const char *url,const char *sites) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        for(NSRunningApplication *app in [NSRunningApplication runningApplicationsWithBundleIdentifier:NSBundle.mainBundle.bundleIdentifier ?: @"com.sky.shiyin.desktop"]){
            if(app.processIdentifier!=NSProcessInfo.processInfo.processIdentifier && !app.terminated){
                [app activateWithOptions:NSApplicationActivateAllWindows];return;
            }
        }
        [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
        menu();
        __attribute__((objc_precise_lifetime)) Player *p=[Player new];
        p.root=[NSURL URLWithString:[NSString stringWithUTF8String:url]];
        p.sites=[NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:sites length:strlen(sites)] options:0 error:nil];
        NSApp.delegate=p;
        [NSApp run];
    }
}
