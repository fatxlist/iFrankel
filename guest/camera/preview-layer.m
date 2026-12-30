// SPDX-License-Identifier: GPL-3.0-or-later
#include "nv12.h"
#ifdef __ARM_NEON
#include <arm_neon.h>
#endif
#import <CoreMedia/CMSync.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#import <objc/runtime.h>
#include <stdlib.h>

// The D27 camera graph uses this helper to copy timing and sample metadata when
// a node replaces an image. It also updates the caller's cached format description.
extern OSStatus BWCMSampleBufferCreateCopyWithNewPixelBuffer(
    CMSampleBufferRef sample, CVPixelBufferRef image, CMVideoFormatDescriptionRef *format,
    CMSampleBufferRef *copy);

@interface IDroidPreviewConverter : NSObject {
  VTPixelTransferSessionRef _transfer;
  CVPixelBufferPoolRef _pool;
  CMVideoFormatDescriptionRef _format;
  size_t _width, _height;
  double _lastPreview;
  double _lastPts;
  double _frameInterval;
  uint8_t *_halfNv12;
  size_t _halfCap;
}
- (BOOL)shouldSkipPreview:(CMSampleBufferRef)sample;
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source;
@end

// Fast 2x2 box-filter downscale of NV12 (viewfinder-only; photos and recordings stay full-res).
static void downsample_nv12_half(const vImage_Buffer src[2], uint8_t *dstY, uint8_t *dstUV,
                                 size_t dstW, size_t dstH) {
  const uint8_t *yBase = (const uint8_t *)src[0].data;
  const size_t yStride = src[0].rowBytes;
  for (size_t y = 0; y < dstH; y++) {
    const uint8_t *row0 = yBase + (2 * y) * yStride;
    const uint8_t *row1 = row0 + yStride;
    uint8_t *out = dstY + y * dstW;
    size_t x = 0;
#ifdef __ARM_NEON
    for (; x + 16 <= dstW; x += 16) {
      uint8x16x2_t a = vld2q_u8(row0 + 2 * x);
      uint8x16x2_t b = vld2q_u8(row1 + 2 * x);
      uint8x16_t avg0 = vrhaddq_u8(a.val[0], a.val[1]);
      uint8x16_t avg1 = vrhaddq_u8(b.val[0], b.val[1]);
      vst1q_u8(out + x, vhaddq_u8(avg0, avg1));
    }
#endif
    for (; x < dstW; x++) {
      unsigned v0 = ((unsigned)row0[2 * x] + row0[2 * x + 1] + 1u) >> 1;
      unsigned v1 = ((unsigned)row1[2 * x] + row1[2 * x + 1] + 1u) >> 1;
      out[x] = (uint8_t)((v0 + v1) >> 1);
    }
  }
  const uint8_t *uvBase = (const uint8_t *)src[1].data;
  const size_t uvStride = src[1].rowBytes;
  const size_t uvW = dstW / 2;
  const size_t uvH = dstH / 2;
  for (size_t y = 0; y < uvH; y++) {
    const uint8_t *row0 = uvBase + (2 * y) * uvStride;
    const uint8_t *row1 = row0 + uvStride;
    uint8_t *out = dstUV + y * dstW;
    size_t x = 0;
#ifdef __ARM_NEON
    for (; x + 8 <= uvW; x += 8) {
      uint16x8x2_t a = vld2q_u16((const uint16_t *)row0 + 2 * x);
      uint16x8x2_t b = vld2q_u16((const uint16_t *)row1 + 2 * x);
      uint8x16_t avg0 = vrhaddq_u8(vreinterpretq_u8_u16(a.val[0]), vreinterpretq_u8_u16(a.val[1]));
      uint8x16_t avg1 = vrhaddq_u8(vreinterpretq_u8_u16(b.val[0]), vreinterpretq_u8_u16(b.val[1]));
      vst1q_u8(out + 2 * x, vhaddq_u8(avg0, avg1));
    }
#endif
    for (; x < uvW; x++) {
      for (size_t c = 0; c < 2; c++) {
        unsigned v0 = ((unsigned)row0[4 * x + c] + row0[4 * x + 2 + c] + 1u) >> 1;
        unsigned v1 = ((unsigned)row1[4 * x + c] + row1[4 * x + 2 + c] + 1u) >> 1;
        out[2 * x + c] = (uint8_t)((v0 + v1) >> 1);
      }
    }
  }
}

// A synchronous VideoToolbox transfer can wait on the same GPU that is
// processing the capture graph. Convert only the preview copy on the CPU.
static bool convertPreview(CVPixelBufferRef source, CVPixelBufferRef image,
                           uint8_t **halfBuf, size_t *halfCap) {
  CFTypeRef matrix = CVBufferCopyAttachment(source, kCVImageBufferYCbCrMatrixKey, NULL);
  const vImage_YpCbCrToARGBMatrix *coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_601_4;
  if (matrix) {
    if (CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_709_2))
      coefficients = kvImage_YpCbCrToARGBMatrix_ITU_R_709_2;
    else if (!CFEqual(matrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4))
      coefficients = NULL;
    CFRelease(matrix);
  }
  if (!coefficients) return false;
  bool full = CVPixelBufferGetPixelFormatType(source) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange;
  size_t srcW = CVPixelBufferGetWidth(source), srcH = CVPixelBufferGetHeight(source);
  size_t dstW = CVPixelBufferGetWidth(image), dstH = CVPixelBufferGetHeight(image);
  if (CVPixelBufferLockBaseAddress(source, kCVPixelBufferLock_ReadOnly)) return false;
  if (CVPixelBufferLockBaseAddress(image, 0)) {
    CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
    return false;
  }
  vImage_Buffer planes[2];
  for (size_t i = 0; i < 2; i++)
    planes[i] = (vImage_Buffer){CVPixelBufferGetBaseAddressOfPlane(source, i),
                               CVPixelBufferGetHeightOfPlane(source, i),
                               CVPixelBufferGetWidthOfPlane(source, i),
                               CVPixelBufferGetBytesPerRowOfPlane(source, i)};
  bool converted = false;
  if (dstW * 2 == srcW && dstH * 2 == srcH && halfBuf && halfCap) {
    size_t need = dstW * dstH * 3 / 2;
    if (need > *halfCap) {
      uint8_t *grown = realloc(*halfBuf, need);
      if (grown) {
        *halfBuf = grown;
        *halfCap = need;
      }
    }
    if (*halfCap >= need) {
      uint8_t *dstY = *halfBuf;
      uint8_t *dstUV = dstY + dstW * dstH;
      downsample_nv12_half(planes, dstY, dstUV, dstW, dstH);
      vImage_Buffer half[2] = {
        {dstY, dstH, dstW, dstW},
        {dstUV, dstH / 2, dstW / 2, dstW},
      };
      converted = nv12_to_bgra(half, image, coefficients, full);
    }
  } else {
    converted = nv12_to_bgra(planes, image, coefficients, full);
  }
  CVPixelBufferUnlockBaseAddress(image, 0);
  CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
  return converted;
}

@implementation IDroidPreviewConverter
- (BOOL)shouldSkipPreview:(CMSampleBufferRef)sample {
  // The provider timestamps frames against the host clock. If the queue is
  // several frames behind, keep updating the viewfinder as it catches up.
  double now = CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock()));
  double pts = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sample));
  if (_lastPts > 0.0 && pts > _lastPts && pts - _lastPts < 0.2) {
    double dt = pts - _lastPts;
    _frameInterval = _frameInterval > 0.0 ? (_frameInterval * 0.75 + dt * 0.25) : dt;
  }
  _lastPts = pts;
  bool highFps = (_frameInterval > 0.010 && _frameInterval < 0.025);
  double maxLag = highFps ? 0.040 : 0.060;
  // When frames are older than maxLag, drop them so the queue drains back to live,
  // while keeping a heartbeat floor (20 fps @60 / 10 fps @30) so sustained lag never
  // freezes the viewfinder.
  double heartbeat = highFps ? 0.050 : 0.100;
  if (now - pts > maxLag && _lastPreview > 0.0 && now - _lastPreview < heartbeat) return YES;
  _lastPreview = now;
  return NO;
}

- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source {
  size_t srcW = CVPixelBufferGetWidth(source), srcH = CVPixelBufferGetHeight(source);
  bool halfScale = (srcW >= 1440 && srcH >= 1000 && (srcW & 3) == 0 && (srcH & 3) == 0);
  size_t width = halfScale ? srcW / 2 : srcW;
  size_t height = halfScale ? srcH / 2 : srcH;
  if (!_pool || width != _width || height != _height) {
    NSDictionary *attributes = @{(id)kCVPixelBufferWidthKey: @(width),
                                 (id)kCVPixelBufferHeightKey: @(height),
                                 (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
                                 (id)kCVPixelBufferIOSurfacePropertiesKey: [NSDictionary dictionary]};
    CVPixelBufferPoolRef pool = NULL;
    if (CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attributes, &pool)) return NULL;
    if (_pool) CVPixelBufferPoolRelease(_pool);
    _pool = pool;
    _width = width;
    _height = height;
  }

  static CFDictionaryRef auxAttributes;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    auxAttributes = (CFDictionaryRef)[@{(id)kCVPixelBufferPoolAllocationThresholdKey: @3} retain];
  });
  CVPixelBufferRef image = NULL;
  if (CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(NULL, _pool, auxAttributes, &image))
    return NULL;
  CMSampleBufferRef copy = NULL;
  bool converted = convertPreview(source, image, &_halfNv12, &_halfCap);
  if (!converted && (_transfer || !VTPixelTransferSessionCreate(NULL, &_transfer)))
    converted = !VTPixelTransferSessionTransferImage(_transfer, source, image);
  if (converted)
    BWCMSampleBufferCreateCopyWithNewPixelBuffer(sample, image, &_format, &copy);
  CVPixelBufferRelease(image);
  return copy;
}

- (void)dealloc {
  free(_halfNv12);
  if (_format) CFRelease(_format);
  if (_pool) CVPixelBufferPoolRelease(_pool);
  if (_transfer) {
    VTPixelTransferSessionInvalidate(_transfer);
    CFRelease(_transfer);
  }
  [super dealloc];
}
@end

static void (*renderSample)(id, SEL, CMSampleBufferRef, id);
static char converterKey;

static void renderPreview(id sink, SEL selector, CMSampleBufferRef sample, id input) {
  CMSampleBufferRef copy = NULL;
  if (sample) {
    CVPixelBufferRef source = CMSampleBufferGetImageBuffer(sample);
    OSType format = source ? CVPixelBufferGetPixelFormatType(source) : 0;
    if (format == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange ||
        format == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) {
      IDroidPreviewConverter *converter = objc_getAssociatedObject(sink, &converterKey);
      if (!converter) {
        converter = [[IDroidPreviewConverter alloc] init];
        objc_setAssociatedObject(sink, &converterKey, converter, OBJC_ASSOCIATION_RETAIN);
        [converter release];
      }
      if ([converter shouldSkipPreview:sample]) return;
      copy = [converter copyPreview:sample image:source];
    }
  }
  renderSample(sink, selector, copy ?: sample, input);
  if (copy) CFRelease(copy);
}

// Primary preview, thumbnails and capture outputs share upstream buffers. Convert
// at the image queue boundary so the compositor can keep its normal wallpaper path.
// Every image queue sink is converted, not only the stock Camera's preview layer
// (AVSpatialOverCaptureVideoPreviewLayer): another app's preview layer (Magnifier, the
// document scanner) is a sink with another ID, and drew the NV12 buffer black.
__attribute__((constructor)) static void installPreviewConversion(void) {
  Class sink = NSClassFromString(@"BWImageQueueSinkNode");
  Method render = class_getInstanceMethod(sink, NSSelectorFromString(@"renderSampleBuffer:forInput:"));
  if (render)
    renderSample = (void *)method_setImplementation(render, (IMP)renderPreview);
}
