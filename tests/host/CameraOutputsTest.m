// SPDX-License-Identifier: GPL-3.0-or-later
// On macOS: clang tests/host/CameraOutputsTest.m -framework Foundation -framework CoreMedia
//   -framework CoreVideo -framework Accelerate -o /tmp/camera-outputs && /tmp/camera-outputs
#import "../../guest/camera/provider.m"
#include <assert.h>

// Stand in for the private object factory. The pump and pixel pools are real.
static struct StreamState state;

@interface FakeCMObject : NSObject {
 @public
  const struct Table *_table;
  void *_storage;
}
@end

@implementation FakeCMObject
- (instancetype)initWithTable:(const struct Table *)table {
  if ((self = [super init])) {
    _table = table;
    _storage = calloc(1, table->base->storage);
    assert(_storage != NULL);
  }
  return self;
}
- (void)dealloc {
  if (_table && _table->base && _table->base->finalize)
    _table->base->finalize((CFTypeRef)self);
  free(_storage);
  [super dealloc];
}
@end

void *CMBaseObjectGetDerivedStorage(CFTypeRef obj) {
  if (obj && [(id)obj isKindOfClass:[FakeCMObject class]])
    return ((FakeCMObject *)obj)->_storage;
  return &state;
}
const void *FigCaptureDeviceGetClassID(void) { return "FigCaptureDevice"; }
const void *FigCaptureStreamGetClassID(void) { return "FigCaptureStream"; }
int CMDerivedObjectCreate(CFAllocatorRef a, const void *t, const void *c, CFTypeRef *d) {
  (void)a;
  (void)c;
  FakeCMObject *obj = [[FakeCMObject alloc] initWithTable:(const struct Table *)t];
  *d = (CFTypeRef)obj;
  return 0;
}
void registerVideoEncoder(OSType codec, NSString *identifier) {}
bool cameraEncoderStarting(void) { return false; }
bool cameraEncoderActive(void) { return false; }

static NSDictionary *pool_config(int width, int height, OSType format) {
  NSDictionary *attrs = @{(id)kCVPixelBufferWidthKey: @(width),
                          (id)kCVPixelBufferHeightKey: @(height),
                          (id)kCVPixelBufferPixelFormatTypeKey: @(format)};
  CVPixelBufferPoolRef pool = NULL;
  assert(!CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attrs, &pool));
  NSDictionary *config = @{@"BufferPool": (id)pool};
  CVPixelBufferPoolRelease(pool);
  return config;
}

static NSDictionary *configuration(int width, int height) {
  return pool_config(width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange);
}

static void test_dynamic_outputs(void) {
  @autoreleasepool {
    CFTypeRef stream = CFSTR("test");
    pthread_mutex_init(&state.lock, NULL);
    pthread_cond_init(&state.done, NULL);
    state.lockInit = true;
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    NSDictionary *af = @{@"hStart": @950, @"vStart": @0, @"width": @50, @"height": @50};
    NSDictionary *ae = @{@"hStart": @0, @"vStart": @950, @"width": @50, @"height": @50};
    set(stream, CFSTR("AFWindowParams"), (CFTypeRef)@[af]);
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@1024);
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@(NAN));
    set(stream, CFSTR("ExposureBias"), (CFTypeRef)@0);
    set(stream, CFSTR("AEWindowParams"), (CFTypeRef)ae);
    uint8_t commands[12];
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 11);
    assert(commands[0] == 248 && commands[5] == 108 && commands[6] == 135);
    close(pair[0]);
    close(pair[1]);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    preview_crop(&state, 1440, 1080);
    const uint8_t replay[] = {108, 135, 5, 160, 4, 56};
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == sizeof(replay));
    assert(!memcmp(commands, replay, sizeof(replay)));
    set(stream, CFSTR("ExposureBias"), NULL);
    set(stream, CFSTR("AEWindowParams"), NULL);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 6);
    assert(commands[0] == 96 && commands[1] == 248);
    close(pair[0]);
    close(pair[1]);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    start_controls(&state, pair[0]);
    preview_crop(&state, 1440, 1080);
    // Only the surviving focus point is replayed, without the old +2 EV.
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 5);
    assert(commands[0] == 248);
    set(stream, CFSTR("AutoFocusNow"), (CFTypeRef)@YES);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 5);
    assert(commands[0] == 248);
    set(stream, CFSTR("AFWindowParams"), NULL);
    assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == 1);
    assert(commands[0] == 2 && !state.point && !state.bias);
    close(pair[0]);
    close(pair[1]);
    state.control = 0;
    __block int previews = 0, frames = 0, photos = 0;
    __block CMTime previewTime = kCMTimeInvalid;
    NSDictionary *previewOnly = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @NO};
    NSDictionary *both = @{@"PrimaryScaler": @YES, @"StillImage": @YES, @"Extra": @YES};
    FrameHandler preview = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 1440);
      previewTime = pts;
      if (++previews == 1)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)both);
    };
    FrameHandler data = ^(CVPixelBufferRef image, CMTime pts) {
      assert(CVPixelBufferGetWidth(image) == 640 && CVPixelBufferGetHeight(image) == 480);
      assert(CMTIME_IS_VALID(pts) && CMTimeCompare(pts, previewTime) == 0);
      assert(!CVPixelBufferLockBaseAddress(image, kCVPixelBufferLock_ReadOnly));
      assert(*(uint8_t *)CVPixelBufferGetBaseAddressOfPlane(image, 0) == 42);
      CVPixelBufferUnlockBaseAddress(image, kCVPixelBufferLock_ReadOnly);
      if (++frames == 2)
        set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);
    };
    FrameHandler photo = ^(CVPixelBufferRef image, CMTime pts) { photos++; };
    NSDictionary *handlers = @{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
                               @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]},
                               @"StillImage": @{@"PixelBufferHandler": [[photo copy] autorelease]}};
    NSDictionary *configs = @{@"PrimaryScaler": configuration(1440, 1080),
                              @"Extra": configuration(640, 480), @"StillImage": configuration(16, 16)};
    set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)handlers);
    set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)configs);
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)previewOnly);

    FILE *input = tmpfile();
    assert(input);
    struct FrameSize sizes[] = {{1440, 1080}, {16, 16}};
    assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
    uint8_t *pixels = malloc(1440 * 1080 * 3 / 2);
    memset(pixels, 42, 1440 * 1080 * 3 / 2);
    for (int i = 0; i < 5; ++i) {
      uint8_t tag = i == 2;
      int64_t ts = 1000000000LL + i * 33333333LL;
      assert(fwrite(&tag, 1, 1, input) == 1);
      assert(fwrite(&ts, sizeof ts, 1, input) == 1);
      assert(fwrite(pixels, sizes[tag].width * sizes[tag].height * 3 / 2, 1, input) == 1);
    }
    free(pixels);
    rewind(input);
    state.control = dup(fileno(input)) + 1;
    state.pumping = true;
    pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
    fclose(input);
    assert(previews == 4 && frames == 2 && photos == 1);
    stream_dispose(stream);
  }
}

static void init_stream(void) {
  assert(!state.lockInit && !state.properties);
  pthread_mutex_init(&state.lock, NULL);
  pthread_cond_init(&state.done, NULL);
  state.lockInit = true;
}

static void test_fps_and_flash_commands(void) {
  init_stream();
  CFTypeRef stream = CFSTR("fps-and-flash");
  state.front = false;
  state.maxFrameRate = 60;
  state.hasStillOutput = true;
  int pair[2];
  assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
  start_controls(&state, pair[0]);
  assert(!set(stream, CFSTR("MinimumFrameRate"), (CFTypeRef)@15));
  assert(!set(stream, CFSTR("MaximumFrameRate"), (CFTypeRef)@60));
  assert(!set(stream, CFSTR("StillImageCaptureNow"),
              (CFTypeRef)@{@"FlashMode": @"ForceFlashOn"}));
  assert(!set(stream, CFSTR("StillImageCaptureNow"),
              (CFTypeRef)@{@"FlashMode": @"ForceFlashOff"}));
  uint8_t commands[8];
  const uint8_t expected[] = {6, 15, 30, 6, 15, 60, 3, 1};
  assert(recv(pair[1], commands, sizeof(commands), MSG_DONTWAIT) == sizeof(expected));
  assert(!memcmp(commands, expected, sizeof(expected)));
  state.control = 0;
  close(pair[0]);
  close(pair[1]);
  stream_dispose(stream);
}

static FILE *small_frames(bool zeroTimestamps) {
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{16, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  uint8_t pixels[16 * 16 * 3 / 2];
  memset(pixels, 42, sizeof pixels);
  for (int i = 0; i < 3; ++i) {
    uint8_t tag = 0;
    int64_t ts = zeroTimestamps ? (i < 2 ? 0 : 1000000000000LL)
                                : 1000000000LL + i * 33333333LL;
    assert(fwrite(&tag, 1, 1, input) == 1);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  return input;
}

static void run_small_frames(CFTypeRef stream, bool zeroTimestamps) {
  FILE *input = small_frames(zeroTimestamps);
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
}

static void test_zero_timestamps(void) {
  init_stream();
  CFTypeRef stream = CFSTR("zero-timestamps");
  __block CMTime frameTime = kCMTimeInvalid;
  __block int previews = 0, extra = 0;
  CMTime before = CMClockGetTime(CMClockGetHostTimeClock());
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTIME_IS_VALID(pts));
    frameTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, frameTime) == 0);
    extra++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(16, 16), @"Extra": configuration(16, 16)});
  run_small_frames(stream, true);
  CMTime after = CMClockGetTime(CMClockGetHostTimeClock());
  assert(previews == 3 && extra == 3);
  // The first nonzero camera timestamp reanchors; it is not an absolute offset from zero.
  assert(CMTimeCompare(frameTime, before) >= 0 && CMTimeCompare(frameTime, after) <= 0);
  stream_dispose(stream);
}

static void test_bgra_output(bool native) {
  init_stream();
  CFTypeRef stream = CFSTR("bgra");
  state.width = 32;
  state.height = 16;
  state.port = CFRetain(CFSTR("PortTypeFront"));
  state.unique = CFRetain(CFSTR("test"));
  CFTypeRef formats = NULL;
  assert(!stream_copy(stream, CFSTR("SupportedFormatsArray"), NULL, &formats));
  NSDictionary *outputs = ((NSArray *)formats)[0][@"SupportedOutputs"];
  NSNumber *bgra = @(kCVPixelFormatType_32BGRA);
  assert([outputs[@"PrimaryScaler"][@"SupportedPixelFormats"] containsObject:bgra]);
  assert(![outputs[@"StillImage"][@"SupportedPixelFormats"] containsObject:bgra]);
  CFRelease(formats);
  __block int previews = 0, frames = 0;
  __block CMTime previewTime = kCMTimeInvalid;
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    previewTime = pts;
    previews++;
  };
  FrameHandler data = ^(CVPixelBufferRef pixel, CMTime pts) {
    assert(CMTimeCompare(pts, previewTime) == 0);
    assert(CVPixelBufferGetPixelFormatType(pixel) == kCVPixelFormatType_32BGRA);
    assert(CVPixelBufferGetWidth(pixel) == (native ? 32 : 8));
    assert(CVPixelBufferGetHeight(pixel) == (native ? 16 : 8));
    assert(!CVBufferCopyAttachment(pixel, kCVImageBufferYCbCrMatrixKey, NULL));
    assert(!CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly));
    for (size_t y = 0; y < CVPixelBufferGetHeight(pixel); ++y) {
      const uint8_t *row = (const uint8_t *)CVPixelBufferGetBaseAddress(pixel)
                           + y * CVPixelBufferGetBytesPerRow(pixel);
      for (size_t x = 0; x < CVPixelBufferGetWidth(pixel); ++x) {
        const uint8_t *c = row + 4 * x;
        assert(c[0] <= 2 && c[1] <= 2 && c[2] >= 253 && c[3] == 255);
      }
    }
    CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);
    frames++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES, @"Extra": @YES});
  set(stream, CFSTR("VideoOutputHandlers"), (CFTypeRef)@{
      @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
      @"Extra": @{@"PixelBufferHandler": [[data copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"), (CFTypeRef)@{
      @"PrimaryScaler": configuration(32, 16), @"Extra": pool_config(native ? 32 : 8, native ? 16 : 8, kCVPixelFormatType_32BGRA)});
  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{32, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  // BT.601 video-range red. In the resized case, the dark sides must be cropped.
  uint8_t pixels[32 * 16 * 3 / 2];
  for (int i = 0; i < 32 * 16; ++i)
    pixels[i] = (native || (i % 32 >= 8 && i % 32 < 24)) ? 81 : 16;
  for (int i = 32 * 16; i < sizeof pixels; i += 2) {
    pixels[i] = 90;
    pixels[i + 1] = 240;
  }
  for (int i = 1; i <= 3; ++i) {
    int64_t ts = i * 33333333LL;
    fputc(0, input);
    assert(fwrite(&ts, sizeof ts, 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeFront"));
  fclose(input);
  assert(previews == 3 && frames == 3);
  stream_dispose(stream);
}

static void test_telephoto_and_stream_properties(void) {
  @autoreleasepool {
    NSDictionary *profile = @{
      @"AVCaptureDevices" : @[
        // Mode 9 is reserved for screen encoder (AirPlay) and must be ignored by camera ISP.
        @{
          @"uniqueName" : @"Ignored Mode 9",
          @"iDroidStream" : @9,
          @"MultiStream" : @{
            @"FigCaptureStreamFormats" : @{
              @"0" : @{@"SensorWidth" : @1920, @"SensorHeight" : @1080}
            }
          }
        },
        // Mode 12 rear telephoto with default port/SensorID and autofocus enabled.
        @{
          @"uniqueName" : @"Back Telephoto Camera",
          @"iDroidStream" : @12,
          @"hasAutoFocus" : @YES,
          @"MultiStream" : @{
            @"FigCaptureStreamFormats" : @{
              @"0" : @{@"SensorWidth" : @4032, @"SensorHeight" : @3024, @"MaxFrameRate" : @60}
            }
          }
        },
        // Front stream with explicit SensorID and fixed focus.
        @{
          @"uniqueName" : @"Front Camera",
          @"iDroidStream" : @7,
          @"hasAutoFocus" : @NO,
          @"MultiStream" : @{
            @"FigCaptureStreamFormats" : @{
              @"0" : @{@"SensorWidth" : @1920, @"SensorHeight" : @1080, @"SensorID" : @0x799}
            }
          }
        }
      ]
    };

    CFTypeRef dev = NULL;
    assert(!create_device_from_profile(kCFAllocatorDefault, profile, &dev) && dev);
    CFTypeRef streamsRef = NULL;
    assert(!device_copy(dev, CFSTR("StreamArray"), NULL, &streamsRef) && streamsRef);
    NSArray *streams = (NSArray *)streamsRef;
    assert(streams.count == 2);

    CFTypeRef tele = (CFTypeRef)streams[0];
    struct StreamState *teleState = CMBaseObjectGetDerivedStorage(tele);
    assert(!strcmp(teleState->device, "/dev/idroid-camera-telephoto-stream"));
    assert(!teleState->front && teleState->hasAutoFocus);
    assert(teleState->sensorID == 0x777);

    CFTypeRef port = NULL;
    assert(!stream_copy(tele, CFSTR("PortType"), NULL, &port));
    assert([(NSString *)port isEqualToString:@"PortTypeBackTelephoto"]);
    CFRelease(port);

    CFTypeRef supported = NULL;
    assert(!stream_copy(tele, CFSTR("SupportedPropertiesDictionary"), NULL, &supported));
    NSDictionary *supportedDict = (NSDictionary *)supported;
    for (NSString *key in @[
           @"SensorDimensions", @"CameraViewMatrix",
           @"OpticalCenterOffsetInPhysicalSensorDimensions", @"ModuleInfo",
           @"WhiteBalanceGain", @"DepthEngineSupportedOutputConfigurations"
         ]) {
      assert(supportedDict[key] != nil);
    }
    CFRelease(supported);

    CFTypeRef dims = NULL;
    assert(!stream_copy(tele, CFSTR("SensorDimensions"), NULL, &dims));
    assert([((NSDictionary *)dims)[@"width"] intValue] == 4032);
    assert([((NSDictionary *)dims)[@"height"] intValue] == 3024);
    CFRelease(dims);

    CFTypeRef matrix = NULL;
    assert(!stream_copy(tele, CFSTR("CameraViewMatrix"), NULL, &matrix));
    NSData *matrixData = (NSData *)matrix;
    assert(matrixData.length == 12 * sizeof(float));
    const float *m = (const float *)matrixData.bytes;
    assert(m[0] == 1.0f && m[5] == 1.0f && m[10] == 1.0f && m[3] == 0.0f && m[11] == 0.0f);
    CFRelease(matrix);

    CFTypeRef offset = NULL;
    assert(!stream_copy(tele, CFSTR("OpticalCenterOffsetInPhysicalSensorDimensions"), NULL, &offset));
    assert([((NSDictionary *)offset)[@"X"] doubleValue] == 0.0);
    assert([((NSDictionary *)offset)[@"Y"] doubleValue] == 0.0);
    CFRelease(offset);

    CFTypeRef modInfo = NULL;
    assert(!stream_copy(tele, CFSTR("ModuleInfo"), NULL, &modInfo));
    NSDictionary *modDict = (NSDictionary *)modInfo;
    assert([modDict[@"sensorID"] intValue] == 0x777);
    assert([modDict[@"SensorID"] intValue] == 0x777);
    assert([modDict[@"ModuleLensID"] intValue] == 0);
    assert([modDict[@"ModuleFocusID"] intValue] == 1);
    CFRelease(modInfo);

    CFTypeRef wb = NULL;
    assert(!stream_copy(tele, CFSTR("WhiteBalanceGain"), NULL, &wb));
    NSDictionary *wbDict = (NSDictionary *)wb;
    assert([wbDict[@"RedGain"] doubleValue] == 1.0);
    assert([wbDict[@"GreenGain"] doubleValue] == 1.0);
    assert([wbDict[@"BlueGain"] doubleValue] == 1.0);
    CFRelease(wb);

    CFTypeRef depth = NULL;
    assert(!stream_copy(tele, CFSTR("DepthEngineSupportedOutputConfigurations"), NULL, &depth));
    assert([((NSArray *)depth) count] == 0);
    CFRelease(depth);

    CFTypeRef formats = NULL;
    assert(!stream_copy(tele, CFSTR("SupportedFormatsArray"), NULL, &formats));
    NSDictionary *fmt0 = ((NSArray *)formats)[0];
    assert([fmt0[@"SensorID"] intValue] == 0x777);
    assert([fmt0[@"VideoMaxFrameRate"] intValue] == 60);
    CFRelease(formats);

    CFTypeRef front = (CFTypeRef)streams[1];
    CFTypeRef frontMod = NULL;
    assert(!stream_copy(front, CFSTR("ModuleInfo"), NULL, &frontMod));
    NSDictionary *frontModDict = (NSDictionary *)frontMod;
    assert([frontModDict[@"SensorID"] intValue] == 0x799);
    assert([frontModDict[@"ModuleLensID"] intValue] == 1);
    assert([frontModDict[@"ModuleFocusID"] intValue] == 0);
    CFRelease(frontMod);

    CFRelease(streamsRef);
    CFRelease(dev);
  }
}

static void test_pts_reanchor_and_monotonicity(void) {
  init_stream();
  CFTypeRef stream = CFSTR("pts-reanchor");
  __block CMTime prevPts = kCMTimeInvalid;
  __block int delivered = 0;
  CMTime before = CMClockGetTime(CMClockGetHostTimeClock());
  FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
    (void)pixel;
    assert(CMTIME_IS_VALID(pts));
    if (CMTIME_IS_VALID(prevPts))
      assert(CMTimeCompare(pts, prevPts) > 0);
    prevPts = pts;
    delivered++;
  };
  set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
  set(stream, CFSTR("VideoOutputHandlers"),
      (CFTypeRef)@{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]}});
  set(stream, CFSTR("VideoOutputConfigurations"),
      (CFTypeRef)@{@"PrimaryScaler": configuration(16, 16)});

  FILE *input = tmpfile();
  assert(input);
  struct FrameSize sizes[] = {{16, 16}, {16, 16}};
  assert(fwrite(sizes, sizeof sizes, 1, input) == 1);
  uint8_t pixels[16 * 16 * 3 / 2];
  memset(pixels, 42, sizeof pixels);
  // 1) Normal start, 2) fast burst ahead of host clock, 3) >2s gap, 4) backward jump.
  const int64_t timestamps[] = {
    1000000000LL,
    1500000000LL,
    5000000000LL,
    4000000000LL,
  };
  for (size_t i = 0; i < sizeof(timestamps) / sizeof(timestamps[0]); ++i) {
    uint8_t tag = 0;
    assert(fwrite(&tag, 1, 1, input) == 1);
    assert(fwrite(&timestamps[i], sizeof timestamps[i], 1, input) == 1);
    assert(fwrite(pixels, sizeof pixels, 1, input) == 1);
  }
  rewind(input);
  state.control = dup(fileno(input)) + 1;
  state.pumping = true;
  pump(CFRetain(stream), dup(fileno(input)), state.session, CFSTR("PortTypeBack"));
  fclose(input);
  CMTime after = CMClockGetTime(CMClockGetHostTimeClock());
  assert(delivered == 4);
  // Re-anchoring must prevent synthetic future offsets (+0.5s/+4s) from leaking into PTS.
  assert(CMTimeCompare(prevPts, before) >= 0 &&
         CMTimeCompare(prevPts, CMTimeAdd(after, CMTimeMake(1, 100))) <= 0);
  stream_dispose(stream);
}

static void write_all(int fd, const void *data, size_t len) {
  const uint8_t *p = (const uint8_t *)data;
  while (len) {
    ssize_t n = write(fd, p, len);
    if (n < 0 && errno == EINTR) continue;
    assert(n > 0);
    p += n;
    len -= (size_t)n;
  }
}

static void test_single_output_zero_copy_and_preview_limit(void) {
  @autoreleasepool {
    init_stream();
    CFTypeRef stream = CFSTR("zero-copy-preview");
    __block int delivered = 0;
    __block CVPixelBufferRef retained[3] = {NULL, NULL, NULL};
    FrameHandler still = ^(CVPixelBufferRef pixel, CMTime pts) {
      (void)pixel;
      (void)pts;
      assert(!"StillImage handler must not run on tag 0");
    };
    FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
      assert(CMTIME_IS_VALID(pts));
      assert(CVPixelBufferGetWidth(pixel) == 64 && CVPixelBufferGetHeight(pixel) == 16);
      CFTypeRef matrix = CVBufferCopyAttachment(pixel, kCVImageBufferYCbCrMatrixKey, NULL);
      assert(matrix && CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4));
      CFRelease(matrix);
      NSDictionary *meta =
          (NSDictionary *)CVBufferCopyAttachment(pixel, CFSTR("MetadataDictionary"), NULL);
      assert([meta[@"PortType"] isEqualToString:@"PortTypeBack"]);
      assert(meta[@"OriginalPresentationTimeStamp"] != nil);
      [meta release];

      uint8_t expectedY = (uint8_t)(10 + delivered);
      uint8_t expectedUV = (uint8_t)(100 + delivered);
      assert(!CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly));
      for (size_t y = 0; y < 16; ++y) {
        const uint8_t *row = (const uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel, 0) +
                             y * CVPixelBufferGetBytesPerRowOfPlane(pixel, 0);
        for (size_t x = 0; x < 64; ++x) assert(row[x] == expectedY);
      }
      for (size_t y = 0; y < 8; ++y) {
        const uint8_t *row = (const uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel, 1) +
                             y * CVPixelBufferGetBytesPerRowOfPlane(pixel, 1);
        for (size_t x = 0; x < 64; ++x) assert(row[x] == expectedUV);
      }
      CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);

      assert(delivered < 3);
      retained[delivered++] = CVPixelBufferRetain(pixel);
    };
    set(stream, CFSTR("VideoOutputsEnabled"),
        (CFTypeRef)@{@"PrimaryScaler": @YES, @"StillImage": @YES});
    set(stream, CFSTR("VideoOutputHandlers"),
        (CFTypeRef)@{
          @"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]},
          @"StillImage": @{@"PixelBufferHandler": [[still copy] autorelease]}
        });
    set(stream, CFSTR("VideoOutputConfigurations"),
        (CFTypeRef)@{
          @"PrimaryScaler": configuration(64, 16),
          @"StillImage": configuration(16, 16)
        });

    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    struct FrameSize sizes[] = {{64, 16}, {16, 16}};
    write_all(pair[1], sizes, sizeof(sizes));
    for (int i = 0; i < 4; ++i) {
      uint8_t tag = 0;
      int64_t ts = 1000000000LL + i * 33333333LL;
      uint8_t yPlane[64 * 16];
      uint8_t uvPlane[64 * 8];
      memset(yPlane, 10 + i, sizeof(yPlane));
      memset(uvPlane, 100 + i, sizeof(uvPlane));
      write_all(pair[1], &tag, 1);
      write_all(pair[1], &ts, sizeof(ts));
      write_all(pair[1], yPlane, sizeof(yPlane));
      write_all(pair[1], uvPlane, sizeof(uvPlane));
    }
    // Frame 3 hits previewLimits == @3 and must be drained cleanly without breaking framing.
    uint8_t metaTag = CAMERA_FRAME_TAG_SCENE_META;
    struct SceneMeta meta = {SCENE_META_AE_STABLE, 777, 25.0f, 0.01f, 128};
    write_all(pair[1], &metaTag, 1);
    write_all(pair[1], &meta, sizeof(meta));
    assert(!shutdown(pair[1], SHUT_WR));

    state.control = dup(pair[0]) + 1;
    state.pumping = true;
    pump(CFRetain(stream), pair[0], state.session, CFSTR("PortTypeBack"));
    close(pair[1]);

    assert(delivered == 3);
    assert(state.sceneMeta.lux == 777);
    for (int i = 0; i < 3; ++i) CVPixelBufferRelease(retained[i]);
    stream_dispose(stream);
  }
}

static void test_dynamic_stream_sizes(void) {
  @autoreleasepool {
    init_stream();
    CFTypeRef stream = CFSTR("dynamic-sizes-preview");
    __block int delivered = 0;
    FrameHandler preview = ^(CVPixelBufferRef pixel, CMTime pts) {
      assert(CMTIME_IS_VALID(pts));
      assert(!CVPixelBufferLockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly));
      size_t w = CVPixelBufferGetWidth(pixel);
      size_t h = CVPixelBufferGetHeight(pixel);
      if (delivered == 0) {
        assert(w == 64 && h == 16);
      } else {
        assert(w == 96 && h == 24);
        const uint8_t *yRow = (const uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel, 0);
        const uint8_t *uvRow = (const uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixel, 1);
        assert(yRow[0] == 42 && yRow[95] == 42);
        assert(uvRow[0] == 142 && uvRow[95] == 142);
      }
      CVPixelBufferUnlockBaseAddress(pixel, kCVPixelBufferLock_ReadOnly);
      delivered++;
    };
    set(stream, CFSTR("VideoOutputsEnabled"), (CFTypeRef)@{@"PrimaryScaler": @YES});
    set(stream, CFSTR("VideoOutputHandlers"),
        (CFTypeRef)@{@"PrimaryScaler": @{@"PixelBufferHandler": [[preview copy] autorelease]}});
    set(stream, CFSTR("VideoOutputConfigurations"),
        (CFTypeRef)@{@"PrimaryScaler": configuration(64, 16)});

    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    struct FrameSize initial[] = {{64, 16}, {16, 16}};
    write_all(pair[1], initial, sizeof(initial));
    {
      uint8_t tag = 0;
      int64_t ts = 1000000000LL;
      uint8_t yPlane[64 * 16];
      uint8_t uvPlane[64 * 8];
      memset(yPlane, 11, sizeof(yPlane));
      memset(uvPlane, 111, sizeof(uvPlane));
      write_all(pair[1], &tag, 1);
      write_all(pair[1], &ts, sizeof(ts));
      write_all(pair[1], yPlane, sizeof(yPlane));
      write_all(pair[1], uvPlane, sizeof(uvPlane));
    }
    set(stream, CFSTR("VideoOutputConfigurations"),
        (CFTypeRef)@{@"PrimaryScaler": configuration(96, 24)});
    {
      uint8_t sizeTag = CAMERA_FRAME_TAG_STREAM_SIZES;
      struct FrameSize resized[] = {{96, 24}, {96, 24}};
      write_all(pair[1], &sizeTag, 1);
      write_all(pair[1], resized, sizeof(resized));

      uint8_t tag = 0;
      int64_t ts = 1016666666LL;
      uint8_t yPlane[96 * 24];
      uint8_t uvPlane[96 * 12];
      memset(yPlane, 42, sizeof(yPlane));
      memset(uvPlane, 142, sizeof(uvPlane));
      write_all(pair[1], &tag, 1);
      write_all(pair[1], &ts, sizeof(ts));
      write_all(pair[1], yPlane, sizeof(yPlane));
      write_all(pair[1], uvPlane, sizeof(uvPlane));
    }
    assert(!shutdown(pair[1], SHUT_WR));

    state.control = dup(pair[0]) + 1;
    state.pumping = true;
    pump(CFRetain(stream), pair[0], state.session, CFSTR("PortTypeBack"));
    close(pair[1]);

    assert(delivered == 2);
    stream_dispose(stream);
  }
}

int main(void) {
  @autoreleasepool {
    test_dynamic_outputs();
    test_fps_and_flash_commands();
    test_bgra_output(true);
    test_bgra_output(false);
    test_zero_timestamps();
    test_zero_timestamps();  // A fresh stream starts its own source-frame clock.
    test_telephoto_and_stream_properties();
    test_pts_reanchor_and_monotonicity();
    test_single_output_zero_copy_and_preview_limit();
    test_dynamic_stream_sizes();
    puts("camera: NV12 and BGRA outputs, telephoto properties, PTS reanchor, reopen: OK");
  }
}
