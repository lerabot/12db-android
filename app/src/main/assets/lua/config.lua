-- EtherCam settings and looks.
--
-- Edit this file on the phone, save, and the app reloads it within a second.
-- It lives in  Android/data/com.ethercam.app/files/lua/config.lua
-- (from a PC:  adb pull / adb push  that path). If something is wrong the app
-- keeps the last good version and shows the error at the bottom of the
-- screen; tap the error to dismiss it.

local M = {}

---------------------------------------------------------------- camera
-- Photos are processed at this size, then upscaled 2x with camcorder detail
-- and grain at the output size: the upscaled-video look. 2000x1500 is half
-- the Pixel's 12 MP (a clean 2:1 downscale) -> 4000x3000 photos. The menu's
-- PHOTO SIZE SD uses 1640x1232 instead, the Pi camera's size. Portrait shots
-- swap the two numbers.
M.capture_width  = 2000
M.capture_height = 1500
M.upscale        = 2       -- 1 or 2
M.jpeg_quality   = 92
M.volume_shutter = true    -- volume keys take a photo
M.preview_top    = 0.35    -- preview position in the spare height: 0 top, 1 bottom
M.remember_last  = true    -- start with the last look, white balance and exposure
M.keep_original  = false   -- also save the phone's unprocessed JPEG (..._orig.jpg)

-- Phone JPEGs come out punchier than the Pi's ISP. These multiply every
-- look's saturation and contrast, to flatten the phone first (calibration).
M.base = { sat = 1.0, con = 1.0 }

-- modes: auto (ATW), "3200" / "5600" (exact, from the sensor's calibration),
-- manual (5600 K + white set on the centre of the picture). Older Android
-- modes still work: daylight cloudy shade twilight fluorescent incandescent
M.white_balance = {
  { label = "ATW",    mode = "auto" },
  { label = "P3200K", mode = "3200" },
  { label = "P5600K", mode = "5600" },
  { label = "MWB",    mode = "manual" },
}
M.default_wb = 1           -- index in the list above

-- shutter presets (1/x s) after AUTO; with one set, ISO follows the picture
M.shutters = { 24, 48, 60, 120 }   -- 48: the 180-degree shutter at 24p

---------------------------------------------------------------- helpers
local floor, max, min = math.floor, math.max, math.min
local function clamp(v) return min(255, max(0, v)) end

-- round to a 32-bit float: the firmware does this maths in C floats, and
-- without it a few values land one step off
local function f32(x)
  if x == 0 then return 0 end
  local m, e = math.frexp(x)
  return math.ldexp(floor(m * 16777216 + 0.5) / 16777216, e)
end

-- piecewise-linear curve through {x, y} points -> table [0..255]
-- (the firmware's _make_curve, value for value)
local function curve(pts)
  local c = {}
  for x = 0, 255 do
    local i = 2
    while i < #pts and x > pts[i][1] do i = i + 1 end
    local a, b = pts[i - 1], pts[i]
    local t = (x - a[1]) / (b[1] - a[1])
    c[x] = floor(clamp(a[2] + t * (b[2] - a[2])))
  end
  return c
end

-- one curve for all three channels, times a per-channel gain (firmware mk())
local function tinted(c, mr, mg, mb)
  return function(i)
    return floor(clamp(f32(c[i] * f32(mr)))), floor(clamp(f32(c[i] * f32(mg)))),
           floor(clamp(f32(c[i] * f32(mb))))
  end
end

---------------------------------------------------------------- looks
-- Each look:
--   name   shown on screen
--   lut    function(i) -> r, g, b   for i = 0..255 (per channel)
--   luma   true: lut is indexed by brightness instead (r,g,b = output colour)
--   sat, con, bri   saturation / contrast / brightness before the lut
--   grain  strength (0-60), noise "video" (DVX100 chroma speckle) or "film"
-- Which ones the camera shows is the M.show list below.

local cd = curve{{0,20},{16,30},{32,42},{64,70},{96,98},{128,126},{160,154},
                 {192,182},{224,210},{240,223},{255,234}}
local cv = curve{{0,4},{16,10},{32,20},{64,50},{96,88},{128,130},{160,170},
                 {192,206},{224,234},{240,244},{255,250}}
local fs = curve{{0,18},{64,55},{128,140},{192,210},{255,252}}
local pu = curve{{0,0},{64,52},{128,148},{192,212},{255,242}}
local bw = curve{{0,0},{64,16},{128,160},{192,242},{255,255}}
local de = curve{{0,30},{64,70},{128,152},{192,222},{255,255}}
local sa = curve{{0,0},{64,50},{128,132},{192,205},{255,255}}
local et = curve{{0,30},{64,78},{128,128},{192,172},{255,215}}

local library = {
  -- Panasonic DVX100-inspired. D: flat, lifted blacks, long highlight knee.
  { name = "CineLike D", lut = tinted(cd, 1.01, 1.00, 0.98), sat = 0.8, con = 0.9,
    grain = 18, noise = "video" },
  -- V: contrasty S curve, warmer and fuller.
  { name = "CineLike V", lut = tinted(cv, 1.03, 1.01, 0.95), grain = 20, noise = "video" },
  { name = "Film Standard", lut = tinted(fs, 0.95, 1.02, 1.08), sat = 0.85, grain = 18 },
  { name = "Punch", sat = 1.3, bri = -0.05, grain = 22,
    lut = function(i)   -- blue lifted in the shadows
      local lift = max(0, f32(65 * f32(1 - f32(i / 105))))
      return floor(clamp(f32(pu[i] * f32(1.05)))), floor(clamp(f32(pu[i] * f32(1.02)))),
             floor(clamp(f32(pu[i] + lift)))
    end },
  { name = "B&W", lut = tinted(bw, 1, 1, 1), sat = 0, grain = 27 },
  { name = "Deep", lut = tinted(de, 0.55, 0.70, 1.35), sat = 0.6, grain = 22 },
  { name = "Sand", lut = tinted(sa, 1.08, 0.92, 0.55), sat = 0.45, grain = 22 },
  { name = "Eterna", lut = tinted(et, 0.96, 1.00, 1.05), sat = 0.75, grain = 15 },
  { name = "TRI-X", luma = true, grain = 15,
    lut = function(i)   -- black -> amber -> green ramp
      local t, mid, hi = i / 255, {242, 183, 8}, {35, 155, 60}
      if t <= 0.18 then return 0, 0, 0 end
      if t <= 0.38 then
        local u = (t - 0.18) / 0.20
        return floor(mid[1] * u), floor(mid[2] * u), floor(mid[3] * u)
      end
      local u = (t - 0.38) / 0.62
      return floor(mid[1] + (hi[1] - mid[1]) * u), floor(mid[2] + (hi[2] - mid[2]) * u),
             floor(mid[3] + (hi[3] - mid[3]) * u)
    end },
  { name = "Cutout", luma = true, sat = 0, grain = 22,
    lut = function(i) local v = i < 65 and 0 or i < 130 and 128 or 255; return v, v, v end },
  { name = "No Filter" },
}

-- Looks the camera shows, in this order (like the Pi camera's filters.txt).
-- Add any name from the library above to bring it back. The first is the
-- startup look unless default_filter says otherwise.
M.show = { "CineLike D", "CineLike V", "B&W" }
M.default_filter = 1

M.filters = {}
for _, name in ipairs(M.show) do
  for _, f in ipairs(library) do
    if f.name == name then M.filters[#M.filters + 1] = f end
  end
end

return M
