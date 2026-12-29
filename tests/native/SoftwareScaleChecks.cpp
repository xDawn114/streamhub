// Linked in place of Sunshine's main. No display init, duplication, server or network calls.
#include "src/platform/windows/display.h"
#include <iostream>
extern "C" {
#include <libavutil/imgutils.h>
}

namespace {
  using scaler_t = video::avcodec_software_encode_device_t;
  using clock_type = std::chrono::steady_clock;
  using capture_t = platf::dxgi::display_ddup_ram_t;
  const uint8_t *watched;
  int copies, refs, aliases;
  bool fail_alloc, fail_ref, fail_scale;

  void require(bool ok, const char *test) {
    if (!ok) {
      std::cerr << "FAIL: " << test << std::endl;
      std::exit(1);
    }
  }

  void setup(scaler_t &dev, int w, int h, int ow, int oh, AVPixelFormat format, bool full) {
    auto *frame = av_frame_alloc();
    require(frame, "frame allocation");
    frame->format = format;
    frame->width = ow;
    frame->height = oh;
    frame->color_range = full ? AVCOL_RANGE_JPEG : AVCOL_RANGE_MPEG;
    dev.colorspace = {full ? video::colorspace_e::rec601 : video::colorspace_e::rec709, full, 8};
    require(dev.set_frame(frame, nullptr) == 0, "set_frame");
    require(dev.init(w, h, frame, format, false) == 0, "scaler init");
    dev.apply_colorspace();
  }

  std::vector<uint8_t> pixels(const AVFrame &f) {
    auto fmt = static_cast<AVPixelFormat>(f.format);
    int n = av_image_get_buffer_size(fmt, f.width, f.height, 1);
    require(n > 0, "output size");
    std::vector<uint8_t> out(n);
    require(av_image_copy_to_buffer(out.data(), n, f.data, f.linesize, fmt, f.width, f.height, 1) == n, "read planes");
    return out;
  }

  void check_capture_lifetime() {
    capture_t cap {};
    cap.width = 320;
    cap.height = 240;
    cap.capture_format = DXGI_FORMAT_UNKNOWN;
    auto img = cap.alloc_img();
    require(cap.dummy_img(img.get()) == 0 && img->row_pitch == 1280, "dummy pitch");
    auto *ram = dynamic_cast<video::avcodec_img_t *>(img.get());
    require(ram && ram->buffer.get(), "capture owner");
    auto *old = img->data;
    cap.capture_format = DXGI_FORMAT_B8G8R8A8_UNORM;
    cap.img_info.RowPitch = 1280;
    require(cap.complete_img(img.get(), false) == 0 && old == img->data, "reuse");
    old[0] = 99;
    video::avcodec_buffer_t held {av_buffer_ref(ram->buffer.get())};
    require(cap.complete_img(img.get(), false) == 0 && old != img->data && held->data[0] == 99, "reader isolation");
    old = img->data;
    cap.img_info.RowPitch = 1536;
    fail_alloc = true;
    require(cap.complete_img(img.get(), false) < 0 && old == img->data && img->row_pitch == 1280, "allocation failure");
    fail_alloc = false;
    require(cap.complete_img(img.get(), false) == 0 && img->row_pitch == 1536, "new pitch");
    size_t bytes = 1536 * cap.height;
    require(ram->buffer->size >= bytes + 16 && ram->buffer->data == img->data, "last scanline padding");
    std::fill_n(img->data, bytes, 0x7f);
    require(cap.dummy_img(img.get()) == 0 && img->row_pitch == 1536 && !img->data[bytes-1], "dummy reuses pitch");
    scaler_t dev;
    setup(dev, 320, 240, 320, 240, AV_PIX_FMT_YUV420P, false);
    watched = img->data;
    fail_ref = true;
    require(dev.convert(*img) < 0 && av_buffer_is_writable(ram->buffer.get()), "ref failure");
    fail_ref = false;
    fail_scale = true;
    require(dev.convert(*img) < 0 && av_buffer_is_writable(ram->buffer.get()), "scale failure");
    fail_scale = false;
    require(dev.convert(*img) == 0 && av_buffer_is_writable(ram->buffer.get()), "recovery");
    img.reset();
    require(held->data[0] == 99, "reader outlives capture");
  }

  double cpu_ms() {
    FILETIME created, exited, kernel, user;
    require(GetProcessTimes(GetCurrentProcess(), &created, &exited, &kernel, &user), "cpu clock");
    auto ms = [](FILETIME t) { return (double(t.dwHighDateTime) * 4294967296.0 + t.dwLowDateTime) / 10000.0; };
    return ms(kernel) + ms(user);
  }

  void compare(const char *name, int w, int h, int stride, int ow, int oh, int rounds,
               AVPixelFormat fmt = AV_PIX_FMT_YUV420P, bool full = false) {
    capture_t cap {};
    cap.width = w;
    cap.height = h;
    cap.capture_format = DXGI_FORMAT_B8G8R8A8_UNORM;
    cap.img_info.RowPitch = stride;
    scaler_t raw, native;
    setup(raw, w, h, ow, oh, fmt, full);
    setup(native, w, h, ow, oh, fmt, full);
    std::array<std::shared_ptr<platf::img_t>, 4> pool;
    std::array<platf::img_t, 4> views;
    for (int i = 0; i < 4; ++i) {
      auto &img = pool[i];
      img = cap.alloc_img();
      require(cap.complete_img(img.get(), false) == 0, "prepare RAM image");
      for (int j = 0; j < stride * h; ++j) {
        img->data[j] = uint8_t((37u * j + 151u * i + 79u * (j >> 10)) ^ (j >> 5));
      }
      // The control sees the same bytes and stride but lacks the capture owner's AVBufferRef.
      auto &v = views[i];
      v.data = img->data;
      v.width = w;
      v.height = h;
      v.row_pitch = stride;
      v.pixel_pitch = 4;
    }
    auto convert = [&](bool owned, int i) {
      auto &img = owned ? *pool[i % 4] : views[i % 4];
      watched = img.data;
      require((owned ? native : raw).convert(img) == 0, "convert");
    };
    for (int i = 0; i < 8; ++i) {
      convert(false, i);
      convert(true, i);
      require(pixels(*raw.frame) == pixels(*native.frame), "pixel comparison including padding");
    }
    auto batch = [&](bool owned, int round) {
      copies = refs = aliases = 0;
      std::array<double, 64> samples;
      double start = cpu_ms();
      for (int i = 0; i < int(samples.size()); ++i) {
        auto t = clock_type::now();
        convert(owned, i);
        samples[i] = std::chrono::duration<double, std::milli>(clock_type::now() - t).count();
      }
      double cpu = cpu_ms() - start;
      std::cout << name << ',' << (owned ? "ram" : "raw") << ',' << round << ',' << copies << ',' << refs << ',' << aliases << ',' << cpu;
      for (double ms : samples) std::cout << ',' << ms;
      std::cout << std::endl;
      int n = int(samples.size());
      require(refs == n && copies == (owned ? 0 : n) && aliases == (owned ? n : 0), "one source ref and no RAM deep copy");
    };
    for (int r = 0; r < rounds; ++r) {
      batch(r % 2 != 0, r);
      batch(r % 2 == 0, r);
      require(pixels(*raw.frame) == pixels(*native.frame), "last frame");
    }
  }
}

extern "C" {
  void __real_av_image_copy(uint8_t *const *, const int *, const uint8_t *const *, const int *, AVPixelFormat, int, int);
  void __wrap_av_image_copy(uint8_t *const *d, const int *ds, const uint8_t *const *s, const int *ss, AVPixelFormat fmt, int w, int h) {
    if (s[0] == watched) ++copies;
    __real_av_image_copy(d, ds, s, ss, fmt, w, h);
  }
  int __real_av_frame_ref(AVFrame *, const AVFrame *);
  int __wrap_av_frame_ref(AVFrame *dst, const AVFrame *src) {
    int rc = __real_av_frame_ref(dst, src);
    if (!rc && src->data[0] == watched) {
      ++refs;
      aliases += dst->data[0] == src->data[0];
    }
    return rc;
  }
  AVBufferRef *__real_av_buffer_allocz(size_t);
  AVBufferRef *__wrap_av_buffer_allocz(size_t size) {
    return fail_alloc ? nullptr : __real_av_buffer_allocz(size);
  }
  AVBufferRef *__real_av_buffer_ref(const AVBufferRef *);
  AVBufferRef *__wrap_av_buffer_ref(const AVBufferRef *ref) {
    return fail_ref && ref->data == watched ? nullptr : __real_av_buffer_ref(ref);
  }
  int __real_sws_scale_frame(SwsContext *, AVFrame *, const AVFrame *);
  int __wrap_sws_scale_frame(SwsContext *ctx, AVFrame *dst, const AVFrame *src) {
    return fail_scale ? AVERROR(EINVAL) : __real_sws_scale_frame(ctx, dst, src);
  }
}

int main(int argc, char **argv) {
  const int rounds = argc == 2 ? std::atoi(argv[1]) : 2;
  require(rounds >= 2 && rounds % 2 == 0, "balanced rounds");
  config::video.min_threads = 2;
  compare("desktop", 2258, 1360, 9216, 2258, 1360, rounds);
  compare("padded", 2258, 1360, 9216, 1920, 1080, rounds);
  compare("tight", 2258, 1360, 9032, 2258, 1360, rounds);
  compare("full444", 1280, 720, 5120, 1280, 720, 2, AV_PIX_FMT_YUV444P, true);
  config::video.min_threads = 1;
  compare("portrait", 640, 480, 2560, 720, 1280, 2);
  check_capture_lifetime();
  std::cout << "PASS" << std::endl;
}
