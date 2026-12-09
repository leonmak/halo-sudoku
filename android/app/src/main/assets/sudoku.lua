-- Halo Sudoku: photographs a sudoku for the phone to solve, then shows the answer.
-- Uploaded and started by the Android app on every connect.
--
-- Halo -> phone (frame.bluetooth.send; the phone sees a 0x01 marker first):
--   R                    ready
--   P                    a photo is starting (button press, or the phone asked)
--   0x07 <jpeg bytes>    part of the photo   } brilliant-msg camera.lua's format
--   0x08                 end of the photo    }
--   W double press   L long press   E<error>
--
-- Phone -> Halo: brilliant-msg messages (data.lua frames and ACKs them), code 0x10:
--   G|<81 givens>|<81 solution>    draw the solved grid; digits 0-9, 0 = empty.
--                                  Givens grey, filled-in digits green
--   M|<color>|<line1>|<line2>|<seconds>   a message, cleared after <seconds> (0 = keep)
--   P                              take a photo
--   C                              clear
--
-- Power: no frame.sleep() anywhere (on Halo that is deep sleep). While idle the
-- loop rests in frame.standby(IDLE_S); while a photo is being sent it doesn't.

HALO_SUDOKU_VERSION = 1

local data = require("data") -- brilliant-msg: frames, reassembles and ACKs messages

local MSG_TEXT = 0x10
local IMAGE_CHUNK, IMAGE_END = 0x07, 0x08
local QUALITY = "HIGH"      -- about 47 KB at 640 px; enough detail for digits
local CHUNKS_PER_PASS = 4
local CAPTURE_TIMEOUT_MS = 5000
local SEND_TIMEOUT_MS = 2000
local IDLE_S = 0.1

-- The display is a 256 px circle: the grid is the 180 px square that fits inside.
local CELL = 20
local GRID = CELL * 9
local X0 = 129 - GRID // 2
local Y0 = 129 - GRID // 2
local GIVEN_COLOR, SOLVED_COLOR = 0x8E8E93, 0x30D158
local THIN, THICK = 0x3A3A3C, 0xFFFFFF

-- Digits are drawn as images, twice the height of the built-in 8 px font, so they fill
-- the cells. Pixel 0 is transparent; 1-3 are three shades of a colour, picked by the
-- palette offset: GIVEN_SET for the puzzle's own digits, SOLVED_SET for the answers.
-- BEGIN GLYPHS (made by tools/digit_glyphs.py; don't edit by hand)
local GLYPH_W, GLYPH_H = 16, 17
local GLYPHS = {
  "\x00\x00\xfc\x00\x00\x02\xfc\x00\x00\x1b\xfc\x00\x03\xff\xfc\x00\x03\xff\xfc\x00\x03\xff\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00\x00\x03\xfc\x00", -- 1
  "\x00\x1b\xfe\x40\x00\xbf\xff\xe0\x02\xff\xff\xf8\x07\xfd\x0b\xfc\x01\xb4\x03\xfc\x00\x00\x03\xfc\x00\x00\x07\xfc\x00\x00\x0f\xf8\x00\x00\x3f\xf0\x00\x00\xff\xc0\x00\x07\xff\x00\x00\x2f\xf8\x00\x01\xff\xd0\x00\x0b\xfe\x00\x00\x0f\xff\xff\xfd\x0f\xff\xff\xfd\x0f\xff\xff\xfd", -- 2
  "\x00\xbf\xf9\x00\x07\xff\xff\xc0\x1f\xff\xff\xf0\x2f\xe0\x2f\xf0\x01\x40\x0f\xf0\x00\x00\x6f\xe0\x00\x2f\xff\x80\x00\x2f\xff\x40\x00\x2f\xff\xd0\x00\x01\x7f\xf0\x00\x00\x0f\xf4\x00\x00\x0b\xf4\x1b\xc0\x0f\xf4\x3f\xe4\x2f\xf0\x1f\xff\xff\xd0\x07\xff\xff\x80\x00\xbf\xf8\x00", -- 3
  "\x00\x00\x7f\xc0\x00\x01\xff\xc0\x00\x03\xff\xc0\x00\x0f\xff\xc0\x00\x2f\xff\xc0\x00\x7f\xbf\xc0\x01\xff\x3f\xc0\x03\xfc\x3f\xc0\x0f\xf4\x3f\xc0\x2f\xd0\x3f\xc0\x7f\xff\xff\xfd\x7f\xff\xff\xfd\x7f\xff\xff\xfd\x00\x00\x3f\xc0\x00\x00\x3f\xc0\x00\x00\x3f\xc0\x00\x00\x3f\xc0", -- 4
  "\x0f\xff\xff\xf0\x0f\xff\xff\xf0\x0f\xff\xff\xf0\x1f\xe0\x00\x00\x1f\xd0\x00\x00\x2f\xeb\xf9\x00\x2f\xff\xff\x80\x2f\xff\xff\xe0\x2f\xe4\x6f\xf4\x01\x80\x0f\xf8\x00\x00\x0b\xf8\x00\x00\x0b\xf8\x0b\xc0\x0f\xf8\x2f\xe4\x6f\xf0\x0f\xff\xff\xe0\x03\xff\xff\x80\x00\x6f\xf8\x00", -- 5
  "\x00\x1b\xfe\x00\x00\xbf\xff\xd0\x02\xff\xff\xf0\x07\xf9\x09\x00\x0f\xf0\x00\x00\x1f\xe7\xfe\x00\x1f\xff\xff\xd0\x2f\xff\xff\xf0\x2f\xf9\x1f\xf8\x2f\xf0\x07\xfc\x2f\xe0\x03\xfc\x2f\xe0\x03\xfc\x1f\xf0\x07\xfc\x0f\xf9\x1f\xf4\x07\xff\xff\xf0\x01\xff\xff\x80\x00\x2f\xf9\x00", -- 6
  "\x2f\xff\xff\xf4\x2f\xff\xff\xf4\x2f\xff\xff\xf4\x00\x00\x0f\xf4\x00\x00\x2f\xe0\x00\x00\x3f\xd0\x00\x00\xbf\x80\x00\x00\xff\x40\x00\x02\xff\x00\x00\x03\xfd\x00\x00\x0b\xfc\x00\x00\x0f\xf4\x00\x00\x2f\xf0\x00\x00\x3f\xd0\x00\x00\xbf\xc0\x00\x00\xff\x40\x00\x02\xff\x00\x00", -- 7
  "\x00\x1f\xf8\x00\x00\xbf\xff\x00\x01\xff\xff\x80\x02\xfd\x2f\xc0\x03\xf4\x1f\xc0\x02\xfc\x2f\xc0\x01\xff\xff\x80\x02\xff\xff\xd0\x0f\xff\xff\xf4\x2f\xf4\x1f\xfc\x3f\xd0\x03\xfc\x3f\xc0\x03\xfd\x3f\xd0\x03\xfc\x2f\xf4\x1f\xfc\x0f\xff\xff\xf4\x03\xff\xff\xd0\x00\x6f\xfa\x00", -- 8
  "\x00\x1f\xf8\x00\x00\xff\xff\x40\x03\xff\xff\xd0\x07\xf8\x1f\xf0\x0f\xf0\x0b\xf4\x0f\xe0\x07\xf4\x0f\xe0\x07\xf4\x0f\xf0\x0b\xf4\x0b\xf9\x1f\xf0\x03\xff\xff\xd0\x00\xff\xff\xc0\x00\x1f\xff\x40\x00\x00\xff\x00\x00\x02\xfd\x00\x00\x03\xfc\x00\x00\x0b\xf4\x00\x00\x1f\xf0\x00", -- 9
}
-- END GLYPHS
local GIVEN_SET, SOLVED_SET = 0, 3

local function shades(offset, rgb)
  local r, g, b = (rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF
  for i = 1, 3 do
    local k = ({ 0.4, 0.7, 1.0 })[i]
    frame.display.assign_color(offset + i, math.floor(r * k), math.floor(g * k), math.floor(b * k))
  end
end

-- Firmware without bitmap() or assign_color() gets the built-in font instead.
local glyphs_ok = frame.display.bitmap ~= nil and frame.display.assign_color ~= nil
  and pcall(shades, GIVEN_SET, GIVEN_COLOR) and pcall(shades, SOLVED_SET, SOLVED_COLOR)

local now = 0
local clear_at = nil
local photo = nil   -- {started, ready} while a capture is being taken or sent
local showing = false

local function send(s) return pcall(frame.bluetooth.send, s) end

-- Photo data must arrive in order and complete: retry until the radio takes it.
local function send_hard(s)
  local tries = 0
  while not send(s) do
    tries = tries + 1
    if tries > SEND_TIMEOUT_MS then error("photo send timed out") end
  end
end

local function split(s)
  local out = {}
  for part in (s .. "|"):gmatch("([^|]*)|") do out[#out + 1] = part end
  return out
end

local function center(s, y, color)
  local x = 129 - #s * 4
  if x < 8 then x = 8 end
  frame.display.text(s, x, y, color)
end

-- Milliseconds since the last loop pass (see nerd_neck.lua / halo_relay.lua).
local clock = { last = nil, sec = nil, passes = 0, rate = 50, fine = false }

local function tick()
  local ok, t = pcall(function() return frame.time.utc() end)
  if not ok or type(t) ~= "number" then return 1000 / clock.rate end
  if t ~= math.floor(t) then clock.fine = true end
  local dt
  if clock.fine then
    dt = clock.last and (t - clock.last) * 1000 or 0
  else
    clock.passes = clock.passes + 1
    if t ~= clock.sec then
      if clock.sec and t - clock.sec == 1 and clock.passes >= 2 then
        clock.rate = clock.rate * 0.5 + clock.passes * 0.5
      end
      clock.sec, clock.passes = t, 0
    end
    dt = 1000 / clock.rate
  end
  clock.last = t
  if dt < 0 or dt > 250 then dt = 1000 / clock.rate end
  return dt
end

local function display_on(on)
  if on == showing then return end
  showing = on
  if frame.display.power_save then pcall(frame.display.power_save, not on) end
end

local function blank()
  frame.display.clear()
  display_on(false)
  clear_at = nil
end

local function message(color, line1, line2, seconds)
  display_on(true)
  frame.display.clear()
  if not pcall(frame.display.circle, 129, 90, 8, color, true) then center("o", 84, color) end
  center(line1:sub(1, 26), 120, color)
  center((line2 or ""):sub(1, 26), 144, 0xFFFFFF)
  clear_at = (seconds and seconds > 0) and now + seconds * 1000 or nil
end

local function draw_grid(givens, solution)
  display_on(true)
  frame.display.clear()
  -- thin cell lines, then thick box lines on top
  for i = 0, 9 do
    if i % 3 ~= 0 then
      frame.display.line(X0 + i * CELL, Y0, X0 + i * CELL, Y0 + GRID, THIN)
      frame.display.line(X0, Y0 + i * CELL, X0 + GRID, Y0 + i * CELL, THIN)
    end
  end
  for i = 0, 3 do
    local p = i * 3 * CELL
    frame.display.rect(X0 + p - 1, Y0 - 1, 2, GRID + 2, THICK, true)
    frame.display.rect(X0 - 1, Y0 + p - 1, GRID + 2, 2, THICK, true)
  end
  for k = 1, 81 do
    local s = solution:sub(k, k)
    if s ~= "0" and s ~= "" then
      local r, c = (k - 1) // 9, (k - 1) % 9
      local given = givens:sub(k, k) ~= "0"
      local x, y = X0 + c * CELL, Y0 + r * CELL
      -- centred in the cell's inside (the line is at x, the next at x + CELL)
      local drawn = glyphs_ok and pcall(frame.display.bitmap,
        x + 1 + (CELL - 1 - GLYPH_W) // 2, y + 1 + (CELL - 1 - GLYPH_H) // 2,
        GLYPH_W, 4, given and GIVEN_SET or SOLVED_SET, GLYPHS[tonumber(s)])
      if not drawn then
        -- the built-in font is 8 px: centre it in the 20 px cell
        frame.display.text(s, x + 7, y + 7, given and GIVEN_COLOR or SOLVED_COLOR)
      end
    end
  end
  clear_at = nil
end

local function start_photo()
  if photo then return end
  pcall(frame.camera.power_save, false)
  frame.camera.capture({ quality = QUALITY })
  photo = { started = now, ready = false }
  send("P")
  message(0x64D2FF, "Hold still", "taking photo...", 0)
end

local function chunk_size()
  return math.min(frame.bluetooth.max_length() - 1, 240)
end

-- Sends a few packets of the photo each pass, so buttons and messages keep working.
local function pump_photo()
  if not photo then return end
  if not photo.ready then
    if frame.camera.image_ready() then
      photo.ready = true
      message(0x64D2FF, "Sending photo", "to the phone...", 0)
    elseif now - photo.started > CAPTURE_TIMEOUT_MS then
      photo = nil
      error("camera timed out")
    else
      return
    end
  end
  for _ = 1, CHUNKS_PER_PASS do
    local chunk = frame.camera.read(chunk_size())
    if chunk == nil then
      send_hard(string.char(IMAGE_END))
      photo = nil
      pcall(frame.camera.power_save, true)
      message(0x64D2FF, "Solving...", "", 0)
      return
    elseif chunk ~= "" then
      send_hard(string.char(IMAGE_CHUNK) .. chunk)
    end
  end
end

local function handle(msg)
  local kind = msg:sub(1, 1)
  if kind == "G" then
    local f = split(msg)
    if #(f[2] or "") == 81 and #(f[3] or "") == 81 then draw_grid(f[2], f[3]) end
  elseif kind == "M" then
    local f = split(msg)
    message(tonumber(f[2]) or 0xFFFFFF, f[3] or "", f[4] or "", tonumber(f[5] or "") or 0)
  elseif kind == "P" then
    start_photo()
  elseif kind == "C" then
    blank()
  end
end

local function step()
  for _, item in ipairs(data.process_raw_items()) do
    if item[1] == MSG_TEXT then handle(item[2]) end
  end
  now = now + tick()
  if clear_at and now >= clear_at then blank() end
  pump_photo()
end

frame.button.single(function() start_photo() end)
if frame.button.double then frame.button.double(function() send("W") end) end
frame.button.long(function() send("L") end)

pcall(frame.camera.power_save, true)
showing = true
blank()
send("R")
while true do
  local ok, err = pcall(step)
  if not ok then
    photo = nil
    send("E" .. tostring(err):sub(1, 60))
    message(0xFF453A, "Error", tostring(err):sub(1, 26), 5)
  end
  if frame.yield then
    frame.yield() -- tests
  elseif frame.standby and not photo then
    pcall(frame.standby, IDLE_S)
  end
end
