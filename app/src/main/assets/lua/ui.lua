-- 12dB interface, styled after the Panasonic AG-DVX100A viewfinder OSD.
-- Restyle freely: save and the app reloads within a second.
--
-- draw(s) runs every frame, touch(e) on every touch.
--
-- Drawing (x, y in screen pixels; y = top edge for text):
--   ui.osd(str, x, y, size, color, align[, edge])  camcorder OSD text (VCR OSD Mono,
--        black edge); capitals are 7 * size tall
--   ui.osd_width(str, size)
--   ui.rect(x, y, w, h, color)            ui.rrect(x, y, w, h, radius, color)
--   ui.circle(x, y, r, color)             ui.ring(x, y, r, width, color)
--   ui.line(x1, y1, x2, y2, width, color) ui.arc(x, y, r, width, start, sweep, color)
--   ui.text(str, x, y, size, color, align)   align "left" | "center" | "right"
--   ui.text_width(str, size)              ui.font("cmu" | "mono" | "sans" | "serif" | "bold")
--   ui.push(x, y, degrees) / ui.pop()     move the origin and turn (clockwise)
--   colors: 0xAARRGGBB, "#RRGGBB", "#AARRGGBB", or ui.rgba(r, g, b, a)
--
-- Camera actions:
--   cam.shutter()  cam.filter(1 | -1)  cam.set_filter(n)  cam.wb(1 | -1)
--   cam.set_ev(n)  exposure compensation in steps (s.ev_min..s.ev_max, s.ev_step EV each)
--   cam.zoom(ratio)  (1 = main lens; s.zoom_min..s.zoom_max; pinch zooms too)
--   cam.setting("detail" | "coring" | "noise" | "chroma" | "contrast" | "ped", n)
--   cam.setting("photo", "HD" | "SD")    (all of these, WB and shutter are saved per look)
--   cam.setting("shutter", n)  (0 = auto, n = n-th preset)   cam.white_set()  (MWB: centre -> white)
--   cam.white_reset()  (MWB: forget the white, the yellow box asks again)
--   cam.focus()  (centre)  cam.focus(x, y)  (screen point: focus + exposure there)
--   cam.view_last()  cam.toast("text")  cam.reset_scripts()  (restore shipped scripts)
--   cam.seq_start()  cam.seq_stop()  (burst while the red button is held)
--   cam.setting("seq_mode", "PHOTO" | "VIDEO")  cam.setting("seq_fps", n)  (global, not per look)
--
-- s (state): w h, preview {x y w h}, filter, filter_index, filter_count,
--   filters {names}, wb, saving, shots, has_photo, time, shot_time,
--   rot (how the phone is held: 0 90 180 270),
--   af ("" | "busy" | "ok" | "fail"), af_time, af_x, af_y (screen point),
--   ev, ev_min, ev_max (exposure steps), ev_step (EV per step; 0 = not supported),
--   zoom, zoom_min, zoom_max, mm (35 mm equivalent now), mm_main (at 1x),
--   settings {detail -4..4, coring 0..8, noise -4..4, chroma -7..7, contrast -7..7,
--             ped -15..15, photo "HD"|"SD", photo_w, photo_h},
--   wb_mode ("auto" "3200" "5600" "manual"), wb_exact (from the sensor calibration),
--   wb_set ("" | "busy" | "ok" | "ng"), wb_set_time, wb_unset (MWB chosen but not set yet),
--   shutter ("AUTO" | "1/60"), shutter_index, shutter_count, shutter_ok (manual exposure possible),
--   exp_den (current exposure is 1/exp_den s), iso,
--   seq (recording), seq_busy (finishing), seq_frames, seq_elapsed, seq_mode, seq_fps,
--   ael (exposure locked while recording; the volume keys move it), ael_ev (that offset, EV),
--   wb_lock (ATW held while recording)
-- e (touch): type ("down" "move" "up" "cancel"), x y, dx dy (from the down), dt

local WHITE = 0xFFFFFFFF
local RED   = 0xFFE0242B
local DIM   = 0xFF8C8C8C
local YELLOW = 0xFFFFD21F
local last, shown_filter, filter_t, down = nil, nil, -10, nil
local ev_drag_t = -10                 -- last time the exposure was dragged
local menu_open, menu_sel = false, 1
local HOLD = 0.4                      -- red button held this long: sequence instead of a photo
local SEQ_RATES = { 2, 3, 4, 5, 6, 8, 10, 12, 15, 24 }   -- 24: "24P", the camera runs at 24 fps

-- zoom presets sit on the lens sweet spots: the camera's widest (the
-- ultrawide on a Pixel), 1x (main lens), 2x (the 48 MP sensor's lossless
-- crop), 4x; plus exactly 35 mm. Chips show the nearest classic focal length,
-- the top bar the true 35 mm-equivalent value.
local CLASSIC = { 12, 13, 14, 16, 18, 20, 24, 28, 35, 40, 50, 70, 85, 100, 135, 200 }
local function classic(mm)
  local best = CLASSIC[1]
  for _, c in ipairs(CLASSIC) do if math.abs(c - mm) < math.abs(best - mm) then best = c end end
  return best
end
local function zoom_stops(s)
  local t = {}
  if s.zoom_min < 0.9 then t[#t + 1] = s.zoom_min end
  t[#t + 1] = 1
  if s.mm_main > 0 then t[#t + 1] = 35 / s.mm_main end
  t[#t + 1] = 2; t[#t + 1] = 4
  local ok = {}
  for _, z in ipairs(t) do if z >= s.zoom_min - 0.01 and z <= s.zoom_max + 0.01 then ok[#ok + 1] = z end end
  return ok
end

-- screen layout (fixed to the phone, like a camera app); shared with touch()
local function layout(s)
  local u = s.w / 100
  local p = s.preview
  local bottom = p.y + p.h
  local cy = math.min(bottom + (s.h - bottom) / 2 - 4 * u, s.h - 26 * u)
  local d = s.w / 200                                -- OSD size: ~33 characters across
  local dt = d * 1.25                                -- top bar and EV: a bit larger
  local yt = p.y - 10 * dt                           -- second row of the top bar
  local mw = ui.osd_width("MENU", dt)
  -- MWB: a RESET chip right of the white balance label
  local ww = ui.osd_width(s.wb, dt)
  local rw = ui.osd_width("RESET", dt * 0.65)
  return {
    u = u, p = p, d = d, dt = dt, line = 10 * dt, yt = yt,
    menu_btn = { x = s.w - 4 * u - mw - 2 * dt, y = yt - 10 * dt - 2 * dt, w = mw + 4 * dt, h = 11 * dt },
    wb_reset = { x = s.w / 2 + ww / 2 + 3 * dt, y = yt - 1 * dt, w = rw + 3 * dt, h = 9 * dt },   -- centred on the WB row
    -- top bar row 2: zoom | white balance | shutter (tap WB / shutter to cycle)
    -- top bar: row 1  ISO100 | 1/60 (centre, tap: shutter) | MENU
    --          row 2  Z49MM  | P5600K (centre, tap: white balance)
    mid_w = ui.osd_width("P5600K", dt) + 4 * u,
    zoom_y  = cy + 16 * u,
    -- manual WB target: the centre 16% of the picture
    wbbox   = { x = p.x + p.w * 0.42, y = p.y + p.h * 0.42, w = p.w * 0.16, h = p.h * 0.16 },
    shutter = { x = s.w / 2, y = cy, r = 9.5 * u },
    play    = { x = 13 * u,  y = cy, r = 6.5 * u },
    wb      = { x = 30 * u,  y = cy, r = 6.5 * u },
    shtr    = { x = 70 * u,  y = cy, r = 6.5 * u },
    look    = { x = 87 * u,  y = cy, r = 6.5 * u },
    -- exposure dial: a ruler in the bar under the picture
    -- EV label left-aligned like the SCENE line, a short ruler right after it
    -- the EV row sits centred between the SCENE line (bottom + 3d, 7d tall)
    -- and the top of the red button's ring
    dial    = { x = 4 * u + ui.osd_width("EV +0.0  ", dt),
                y = ((bottom + 10 * d) + (cy - 10 * u)) / 2 - 3.5 * dt,
                w = s.w - 4 * u - (4 * u + ui.osd_width("EV +0.0  ", dt)) - 2 * d, h = 3 * u },
  }
end

local function hit(b, x, y)
  local dx, dy = x - b.x, y - b.y
  return dx * dx + dy * dy <= (b.r * 1.3) ^ 2
end

-- "EV +1.3": one decimal, built by hand (LuaJ's string.format is limited)
local function ev_text(s)
  local v = s.ev * s.ev_step
  if s.ael then v = v + s.ael_ev end                                 -- recording: locked + volume keys
  local t = math.floor(math.abs(v) * 10 + 0.5)                       -- tenths
  local name = s.ael and "AEL" or "EV "
  if t == 0 then return name .. " 0.0" end
  return name .. (v > 0 and "+" or "-") .. math.floor(t / 10) .. "." .. (t % 10)
end

-- exposure step under screen x on the dial
local function ev_at(s, D, x)
  local f = math.max(0, math.min(1, (x - D.x) / D.w))
  return s.ev_min + math.floor(f * (s.ev_max - s.ev_min) + 0.5)
end

-- exposure dial: ruler from ev_min to ev_max, whole EVs long ticks, a
-- marker on the current value; bright while being dragged
local function dial(s, D, d, dt, xl)
  if s.ev_step <= 0 or s.ev_max <= s.ev_min then
    ui.osd("EV --", xl, D.y, dt, DIM); return
  end
  local active = s.time - ev_drag_t < 1.2
  local col = s.ael and YELLOW or active and 0xFFFFE27A or WHITE
  ui.osd(ev_text(s), xl, D.y, dt, col)
  local y = D.y + 3.5 * dt                                           -- level with the label
  ui.line(D.x, y, D.x + D.w, y, 0.45 * d, 0xFF777777)
  local n = s.ev_max - s.ev_min
  for i = s.ev_min, s.ev_max do
    local x = D.x + D.w * (i - s.ev_min) / n
    local whole = math.abs(i * s.ev_step - math.floor(i * s.ev_step + 0.5)) < 0.01
    local h = whole and 2.8 * d or 1.2 * d
    ui.line(x, y - h, x, y + h, (whole and 0.6 or 0.4) * d, whole and WHITE or 0xFF999999)
  end
  local ev = s.ev
  if s.ael then ev = math.max(s.ev_min, math.min(s.ev_max, s.ev + s.ael_ev / s.ev_step)) end
  local mx = D.x + D.w * (ev - s.ev_min) / n
  ui.circle(mx, y, 2.0 * d, col)
end

local function zoom_label(s, z)
  if s.mm_main > 0 then return tostring(classic(s.mm_main * z)) end
  return (z < 1 and "." .. math.floor(z * 10) or tostring(z)) .. "X"
end
local function zoom_text(s)
  if s.mm_main > 0 then return "Z" .. math.floor(s.mm + 0.5) .. "MM" end
  return "Z" .. math.floor(s.zoom * 10 + 0.5) / 10 .. "X"
end

-- zoom chips: the presets this camera can reach, centred in a row
local function zoom_chips(s, L)
  local u, d = L.u, L.d
  local stops = zoom_stops(s)
  local cw, gap = 13 * u, 3 * u
  local x0 = s.w / 2 - (#stops * cw + (#stops - 1) * gap) / 2
  local chips = {}
  for i, z in ipairs(stops) do
    chips[i] = { z = z, x = x0 + (i - 1) * (cw + gap), y = L.zoom_y - 3.5 * u, w = cw, h = 7 * u }
  end
  return chips
end

-- the DVX-style menu: label, value(s), change(s, step)
local function signed(n) return n > 0 and "+" .. n or tostring(n) end
local MENU = {
  { "SCENE FILE",    function(s) return s.filter:upper() end,
                     function(s, k) cam.filter(k) end },
  { "DETAIL LEVEL",  function(s) return signed(s.settings.detail) end,
                     function(s, k) cam.setting("detail", s.settings.detail + k) end },
  { "DETAIL CORING", function(s) return tostring(s.settings.coring) end,
                     function(s, k) cam.setting("coring", s.settings.coring + k) end },
  { "CHROMA LEVEL",  function(s) return signed(s.settings.chroma) end,
                     function(s, k) cam.setting("chroma", s.settings.chroma + k) end },
  { "CONTRAST",      function(s) return signed(s.settings.contrast) end,
                     function(s, k) cam.setting("contrast", s.settings.contrast + k) end },
  { "MASTER PED",    function(s) return signed(s.settings.ped) end,
                     function(s, k) cam.setting("ped", s.settings.ped + k) end },
  { "NOISE LEVEL",   function(s) return signed(s.settings.noise) end,
                     function(s, k) cam.setting("noise", s.settings.noise + k) end },
  { "PHOTO SIZE",    function(s) return s.settings.photo .. " " .. s.settings.photo_w end,
                     function(s, k) cam.setting("photo", s.settings.photo == "HD" and "SD" or "HD") end },
  { "WHITE BAL",     function(s) return s.wb end, function(s, k) cam.wb(k) end },
  { "WHITE SET",     function(s) return s.wb_mode == "manual" and "SET" or "MWB ONLY" end,
                     function(s, k) cam.white_set() end },
  { "SHUTTER",       function(s) return s.shutter_ok and s.shutter or "AUTO ONLY" end,
                     function(s, k) cam.setting("shutter", (s.shutter_index + k) % (s.shutter_count + 1)) end },
  { "SEQ MODE",      function(s) return s.seq_mode end,
                     function(s, k) cam.setting("seq_mode", s.seq_mode == "PHOTO" and "VIDEO" or "PHOTO") end },
  { "SEQ RATE",      function(s) return s.seq_fps == 24 and "24P" or s.seq_fps .. " FPS" end,
                     function(s, k)
                       local i = 1
                       for j, r in ipairs(SEQ_RATES) do if r <= s.seq_fps then i = j end end
                       i = math.max(1, math.min(#SEQ_RATES, i + k))
                       cam.setting("seq_fps", SEQ_RATES[i])
                     end },
  { "EXIT" },
}
-- menu geometry inside the picture rectangle
local function menu_rows(L)
  local p, d = L.p, L.d
  local rows, rh = {}, 15 * d
  local y0 = p.y + 22 * d
  for i = 1, #MENU do rows[i] = { y = y0 + (i - 1) * rh, h = rh } end
  return rows, { lx = p.x + 6 * d, minus = p.x + p.w - 80 * d, plus = p.x + p.w - 10 * d,
                 vx = p.x + p.w - 43 * d }          -- value: up to 10 characters
end
local function draw_menu(s, L)
  local p, d = L.p, L.d
  ui.rect(p.x, p.y, p.w, p.h, 0xB8000000)
  ui.osd("SCENE FILE F" .. s.filter_index .. " MENU", p.x + 6 * d, p.y + 8 * d, d)
  ui.line(p.x + 6 * d, p.y + 17 * d, p.x + p.w - 6 * d, p.y + 17 * d, 0.4 * d, 0xFF888888)
  local rows, X = menu_rows(L)
  for i, m in ipairs(MENU) do
    local r = rows[i]
    local ty = r.y + 4 * d
    local sel = (i == menu_sel)
    if sel then ui.rect(p.x + 2 * d, r.y, p.w - 4 * d, r.h, 0x40FFFFFF) end
    ui.osd((sel and ">" or " ") .. m[1], X.lx, ty, d, sel and 0xFFFFE27A or WHITE)
    if m[2] then
      ui.osd("<", X.minus, ty, d)
      ui.osd(m[2](s), X.vx, ty, d, WHITE, "center")
      ui.osd(">", X.plus, ty, d)
    end
  end
  ui.osd("TAP < > TO CHANGE", p.x + p.w / 2, p.y + p.h - 12 * d, d * 0.8, 0xFF999999, "center")
end
local function menu_touch(s, L, x, y)
  local rows, X = menu_rows(L)
  local d = L.d
  for i, r in ipairs(rows) do
    if y >= r.y and y < r.y + r.h then
      menu_sel = i
      local m = MENU[i]
      if not m[2] then menu_open = false; return end               -- EXIT
      if x >= X.minus - 6 * d and x <= X.minus + 12 * d then m[3](s, -1)
      elseif x >= X.plus - 8 * d then m[3](s, 1)
      elseif x > X.minus + 12 * d then m[3](s, 1) end                -- tap the value: next
      return
    end
  end
end

local function pad(n, w) local t = tostring(math.floor(n)); return string.rep("0", w - #t) .. t end

-- status line in camcorder OSD style: "CAM STBY" / "CAM * REC" / "CAM SAVE"
local function status(s, x, y, d)
  ui.osd("CAM", x, y, d)
  local rx = x + ui.osd_width("CAM ", d)
  if s.time - s.shot_time < 1.0 then
    ui.circle(rx + 3.5 * d, y + 3.5 * d, 3 * d, RED)               -- REC dot
    ui.osd("REC", rx + 9 * d, y, d)
  elseif s.saving > 0 then
    if math.floor(s.time * 3) % 2 == 0 then ui.osd("SAVE", rx, y, d) end
  else
    ui.osd("STBY", rx, y, d)
  end
end

function draw(s)
  last = s
  local L = layout(s)
  local u, p = L.u, L.p
  if s.filter ~= shown_filter then
    if shown_filter then filter_t = s.time end
    shown_filter = s.filter
  end

  -- all text lives in the black bars, the picture stays clean
  local d, dt, line, yt = L.d, L.dt, L.line, L.yt
  local xl, xr = 4 * u, s.w - 4 * u

  -- top bar, bottom-aligned to the picture
  local auto = s.shutter == "AUTO" and not s.ael         -- values the camera chose: grey
  if s.iso > 0 then ui.osd("ISO" .. s.iso, xl, yt - line, dt, auto and DIM or WHITE) end
  if s.exp_den > 0 then ui.osd("1/" .. s.exp_den, s.w / 2, yt - line, dt, auto and DIM or WHITE, "center") end
  local M = L.menu_btn
  ui.rrect(M.x, M.y, M.w, M.h, dt, menu_open and 0xFFFFFFFF or 0x40FFFFFF)
  ui.osd("MENU", M.x + 2 * dt, yt - line, dt, menu_open and 0xFF000000 or WHITE, "left", menu_open and 0 or nil)
  ui.osd(zoom_text(s), xl, yt, dt)
  ui.osd(s.wb_cal and "WB CAL" or s.wb_lock and s.wb .. " LOCK" or s.wb, s.w / 2, yt, dt, (s.wb_mode == "manual" and s.wb_unset) and YELLOW or WHITE, "center")
  if s.wb_mode == "manual" and not s.wb_cal and not s.wb_lock then  -- RESET chip (dim: nothing set)
    local R, rd = L.wb_reset, dt * 0.65
    ui.rrect(R.x, R.y, R.w, R.h, dt, 0x40FFFFFF)
    ui.osd("RESET", R.x + R.w / 2, R.y + R.h / 2 - 3.5 * rd, rd, s.wb_unset and DIM or WHITE, "center")
  end

  -- under the picture: scene file (the look), position, focus
  local yb = p.y + p.h + 3 * d
  local scene = "SCENE F" .. s.filter_index .. " " .. s.filter:upper()
  if s.time - filter_t < 0.9 then                     -- just changed: brighter, with arrows
    ui.osd("< " .. scene .. " >", xl, yb, d, 0xFFFFE27A)
  else
    ui.osd(scene, xl, yb, d)
  end
  ui.osd(s.filter_index .. "/" .. s.filter_count, xr, yb, d, WHITE, "right")
  local fa = s.time - s.af_time
  -- focus status on the SCENE line, left of the look count (the EV dial
  -- takes the whole second line)
  local afx = xr - ui.osd_width(s.filter_index .. "/" .. s.filter_count .. "  ", d)
  if s.af == "busy" then ui.osd("AF", afx, yb, d, WHITE, "right")
  elseif s.af == "ok" and fa < 2 then ui.osd("AF OK", afx, yb, d, WHITE, "right")
  elseif s.af == "fail" and fa < 2 then ui.osd("AF NG", afx, yb, d, RED, "right") end
  dial(s, L.dial, d, dt, xl)

  -- focus bracket: blinks while focusing, then white (locked) or red (no lock)
  local fa = s.time - s.af_time
  if s.af ~= "" and fa < 1.5 and (s.af ~= "busy" or math.floor(s.time * 8) % 2 == 0) then
    local r, k = 7 * u, 2.5 * u
    local col = s.af == "fail" and RED or WHITE
    for _, c in ipairs{ {-1, -1}, {1, -1}, {-1, 1}, {1, 1} } do
      local x, y = s.af_x + c[1] * r, s.af_y + c[2] * r
      ui.line(x, y, x - c[1] * k, y, 0.5 * u, col)
      ui.line(x, y, x, y - c[2] * k, 0.5 * u, col)
    end
  end

  -- manual white balance: while not set, a yellow box in the centre; tap it
  -- (or hold 0.5 s, a ring fills) to set white from what's inside. Holding
  -- the centre works again later to re-set; a tap then focuses.
  if s.wb_mode == "manual" and not menu_open then
    local B = L.wbbox
    local holding = down and down.wb and not down.fired
    if s.wb_unset or holding then
      local col = YELLOW
      ui.line(B.x, B.y, B.x + B.w, B.y, 0.35 * u, col); ui.line(B.x, B.y + B.h, B.x + B.w, B.y + B.h, 0.35 * u, col)
      ui.line(B.x, B.y, B.x, B.y + B.h, 0.35 * u, col); ui.line(B.x + B.w, B.y, B.x + B.w, B.y + B.h, 0.35 * u, col)
      if s.wb_unset and not holding then
        ui.osd("TAP FOR WB", B.x + B.w / 2, B.y + B.h + 2 * d, d * 0.8, YELLOW, "center")
      end
    end
    if holding then
      local f = math.min(1, (s.time - down.t) / 0.5)
      ui.arc(B.x + B.w / 2, B.y + B.h / 2, B.w * 0.3, 0.6 * u, -90, 360 * f, YELLOW)
      if f >= 1 then down.fired = true; cam.white_set() end
    end
    local fresh = s.time - s.wb_set_time < 1.5
    if fresh and (s.wb_set == "ok" or s.wb_set == "ng") then
      ui.osd(s.wb_set == "ok" and "WB OK" or "WB NG", B.x + B.w / 2, B.y + B.h / 2 - 3.5 * d, d,
             s.wb_set == "ok" and WHITE or RED, "center")
    end
  end

  -- shutter flash
  local since = s.time - s.shot_time
  if since < 0.12 then
    ui.rect(p.x, p.y, p.w, p.h, ui.rgba(255, 255, 255, math.floor(180 * (1 - since / 0.12))))
  end

  if menu_open then draw_menu(s, L) end

  -- zoom presets
  for _, c in ipairs(zoom_chips(s, L)) do
    local on = math.abs(s.zoom - c.z) < 0.03
    ui.rrect(c.x, c.y, c.w, c.h, 1.5 * u, on and 0xFFFFFFFF or 0x30FFFFFF)
    ui.osd(zoom_label(s, c.z), c.x + c.w / 2, c.y + c.h / 2 - 3.5 * L.d * 0.8, L.d * 0.8,
           on and 0xFF000000 or WHITE, "center", on and 0 or nil)
  end

  -- held long enough: a sequence
  if down and down.shutter and not down.seq and s.time - down.t >= HOLD then
    down.seq = true; cam.seq_start()
  end
  -- sequence: "REC 0042 6F" right of the second top row, blinking dot
  if s.seq then
    local txt = "REC " .. pad(s.seq_frames, 4)
    local tw = ui.osd_width(txt, dt)
    if math.floor(s.time * 2) % 2 == 0 then ui.circle(xr - tw - 5 * dt, yt + 3.5 * dt, 3 * dt, RED) end
    ui.osd(txt, xr, yt, dt, WHITE, "right")
  elseif s.seq_busy then
    if math.floor(s.time * 3) % 2 == 0 then ui.osd("SAVE", xr, yt, dt, WHITE, "right") end
  end

  -- REC button (a square while a sequence runs)
  local sh = L.shutter
  ui.ring(sh.x, sh.y, sh.r, 1.0 * u, 0xFFDDDDDD)
  if s.seq then
    local k = sh.r * 0.5
    ui.rrect(sh.x - k, sh.y - k, 2 * k, 2 * k, 1.2 * u, RED)
  elseif down and down.shutter then
    ui.circle(sh.x, sh.y, sh.r - 3.2 * u, RED)                       -- pressed
  else
    ui.circle(sh.x, sh.y, sh.r - 2.2 * u, s.saving > 0 and 0xFF7A1418 or RED)
  end
  if s.saving > 0 then ui.arc(sh.x, sh.y, sh.r + 2.2 * u, 0.7 * u, (s.time * 360) % 360, 90, WHITE) end

  -- PLAY (last photo), WB, SHTR (shutter speed) and LOOK buttons; their labels turn with the phone too
  local bd = u * 0.42
  for _, b in ipairs{ { L.play, "PLAY", s.has_photo and WHITE or DIM }, { L.wb, "WB", WHITE },
                      { L.shtr, "SHTR", s.shutter_ok and WHITE or DIM }, { L.look, "LOOK", WHITE } } do
    local c = b[1]
    ui.ring(c.x, c.y, c.r, 0.4 * u, 0xFF777777)
    ui.push(c.x, c.y, -s.rot)
    ui.osd(b[2], 0, -3.5 * bd, bd, b[3], "center")
    ui.pop()
  end
end

function touch(e)
  if not last then return end
  local L = layout(last)
  local u = L.u
  local s, D = last, L.dial
  -- the dial's touch area: the ruler plus a finger's width around it
  local on_ruler = function(x, y) return y >= D.y - 4 * u and y <= D.y + D.h + 4 * u and x >= D.x - 3 * u and x <= D.x + D.w + 3 * u end
  local on_label = function(x, y) return y >= D.y - 4 * u and y <= D.y + D.h + 4 * u and x < D.x - 3 * u end
  if e.type == "cancel" then                                        -- a pinch took over
    if down and down.seq then cam.seq_stop() end
    down = nil; return
  end
  if e.type == "down" then
    down = { x = e.x, y = e.y, mode = nil }
    local M = L.menu_btn
    if e.x >= M.x - 2 * u and e.x <= M.x + M.w + 2 * u and e.y >= M.y - 2 * u and e.y <= M.y + M.h + 2 * u then
      menu_open = not menu_open; down = nil; return
    end
    local p = L.p
    if menu_open and e.x >= p.x and e.x <= p.x + p.w and e.y >= p.y and e.y <= p.y + p.h then
      menu_touch(s, L, e.x, e.y); down = nil; return
    end
    local R = L.wb_reset
    if s.wb_mode == "manual" and not s.wb_lock and e.x >= R.x - u and e.x <= R.x + R.w + 2 * u
       and e.y >= R.y - 2 * u and e.y <= R.y + R.h + 2 * u then
      cam.white_reset(); down = nil; return                          -- MWB: RESET
    end
    local yt, mid = L.yt, math.abs(e.x - s.w / 2) <= L.mid_w / 2
    if mid and e.y >= yt - 3 * L.dt and e.y <= yt + 9 * L.dt then cam.wb(1); down = nil; return end   -- WB
    if mid and e.y >= yt - L.line - 3 * L.dt and e.y < yt - 3 * L.dt and s.shutter_ok then            -- shutter
      cam.setting("shutter", (s.shutter_index + 1) % (s.shutter_count + 1)); down = nil; return
    end
    local B = L.wbbox
    if s.wb_mode == "manual" and not menu_open and e.x >= B.x - 2 * u and e.x <= B.x + B.w + 2 * u
       and e.y >= B.y - 2 * u and e.y <= B.y + B.h + 2 * u then
      down.wb = true; down.t = s.time                                -- draw() times the hold
    end
    for _, c in ipairs(zoom_chips(s, L)) do
      if e.x >= c.x - u and e.x <= c.x + c.w + u and e.y >= c.y - 2 * u and e.y <= c.y + c.h + 2 * u then
        cam.zoom(c.z); down = nil; return
      end
    end
    if s.ev_step > 0 and on_ruler(e.x, e.y) and not s.seq then       -- dial: set where touched
      down.mode = "ev"; cam.set_ev(ev_at(s, D, e.x)); ev_drag_t = s.time
    end
    if hit(L.shutter, e.x, e.y) then                                 -- tap: photo; hold: sequence
      down.shutter = true; down.t = s.time
    end
  elseif e.type == "move" and down and down.wb and (math.abs(e.dx) > 3 * u or math.abs(e.dy) > 3 * u) then
    down.wb = false                                                  -- moved: not a hold
  elseif e.type == "move" and down and down.mode == "ev" then
    cam.set_ev(ev_at(s, D, e.x)); ev_drag_t = s.time                 -- slide along the dial
  elseif e.type == "up" and down and down.shutter then
    if down.seq then cam.seq_stop() else cam.shutter() end
    down = nil
  elseif e.type == "up" and down then
    if down.mode == "ev" or down.fired then
      -- dial gesture or white-balance hold ends: nothing else
    elseif down.wb and s.wb_unset and math.abs(e.dx) < 3 * u and math.abs(e.dy) < 3 * u then
      cam.white_set()                                                -- yellow box showing: a tap sets it
    elseif math.abs(e.dx) < 3 * u and math.abs(e.dy) < 3 * u then
      local p = L.p
      local yb = p.y + p.h + 3 * L.d                                 -- the SCENE line
      if e.y >= yb - 3 * L.d and e.y <= yb + 9 * L.d then cam.filter(1)   -- tap it: next look
      elseif hit(L.wb, e.x, e.y) then cam.wb(1)
      elseif hit(L.play, e.x, e.y) then cam.view_last()
      elseif hit(L.shtr, e.x, e.y) and s.shutter_ok then            -- next shutter speed
        cam.setting("shutter", (s.shutter_index + 1) % (s.shutter_count + 1))
      elseif hit(L.look, e.x, e.y) then cam.filter(1)
      elseif on_label(e.x, e.y) and not s.seq then
        cam.set_ev(0); ev_drag_t = s.time                            -- tap "EV": back to 0
      elseif e.x >= p.x and e.x <= p.x + p.w and e.y >= p.y and e.y <= p.y + p.h then
        cam.focus(e.x, e.y)                                          -- tap the picture
      end
    end
    down = nil
  end
end
