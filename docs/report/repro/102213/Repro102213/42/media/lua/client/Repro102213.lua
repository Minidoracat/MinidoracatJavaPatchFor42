-- Reproduction for forum topic 102213: NullPointerException in IsoRoom.hasLightSwitches
-- (IsoLightSwitch.chunkLoaded <- IsoChunk.loadInMainThread) for squares of player-built rooms.
--
-- Single player, -debug, vanilla API only. Every step prints one console line starting with "[Repro102213]".
-- Start it either way:
--   * main menu -> debug scenario "Repro 102213 - stale player-built room" (starts by itself), or
--   * any single-player game: Repro102213.start() in the debug console (it teleports to the start point first).
--
-- What it does:
--   1. At 14322,4969 build 8 closed 3x3 rooms (wooden walls, a floor on z=1 as the roof), each in its own chunk,
--      and wait until their squares report a room.
--   2. Each cycle: teleport about 4000 tiles away, wait FAR_MS, teleport back, then for TOGGLE_MS add or remove
--      one wall next to the player on every tick. Each toggle is an IsoRegions change near chunks that are still
--      queued for loadInMainThread; the rebuild clears the player-built IsoRooms those queued squares point to.
--   3. On vanilla the NPE is caught in IngameState and the game drops back to the main menu.
--      If CYCLES cycles finish without that, it prints "DONE ... not reproduced".

Repro102213 = Repro102213 or {}
local R = Repro102213

local TAG = "[Repro102213] "
local A = { x = 14322, y = 4969 }           -- start point of the vanilla Trailer3 building scenario
local FAR = { x = 10758, y = 9772 }         -- about 4000 tiles away
local W_WALL, N_WALL = "walls_exterior_wooden_01_40", "walls_exterior_wooden_01_41"
local ROOF = "carpentry_02_58"
-- top-left inner square of each room, relative to A (each in a different chunk, 20-50 tiles from A)
local ROOMS = { { -36, -28 }, { 28, -30 }, { 34, 8 }, { -40, 14 }, { 6, 34 }, { -12, -40 }, { 20, 26 }, { -28, -6 } }
local SIZE = 3
local TRIGGER = { x = A.x + 3, y = A.y + 3 }  -- the wall that is added/removed every tick
R.CYCLES = R.CYCLES or 12
R.FAR_MS = R.FAR_MS or 6000
R.TOGGLE_MS = R.TOGGLE_MS or 8000

local function log(msg) print(TAG .. msg) end

local function sqAt(x, y, z) return getCell():getGridSquare(x, y, z) end

local function getOrCreate(x, y, z)
    local sq = sqAt(x, y, z)
    if not sq then
        sq = IsoGridSquare.new(getCell(), nil, x, y, z)
        getCell():ConnectNewSquare(sq, true)
    end
    return sq
end

local function clearAllButFloor(sq)
    local floor = sq:getFloor()
    for i = sq:getObjects():size() - 1, 0, -1 do
        local o = sq:getObjects():get(i)
        if o ~= floor then sq:RemoveTileObject(o) end
    end
end

local function addWall(x, y, sprite, north)
    local sq = sqAt(x, y, 0)
    local wall = IsoThumpable.new(getCell(), sq, sprite, nil, north, nil)
    wall:setCanPassThrough(false)
    sq:AddSpecialObject(wall)
end

local function teleport(p, x, y)
    p:teleportTo(x, y, 0)
    p:setX(x + 0.5); p:setY(y + 0.5); p:setLastX(x + 0.5); p:setLastY(y + 0.5)
end

local function roomOrigin(r) return A.x + r[1], A.y + r[2] end

local function roomsRecognized()
    local n = 0
    for _, r in ipairs(ROOMS) do
        local x, y = roomOrigin(r)
        local sq = sqAt(x + 1, y + 1, 0)
        if sq and sq:getRoom() then n = n + 1 end
    end
    return n
end

local function allRoomSquaresLoaded()
    for _, r in ipairs(ROOMS) do
        local x, y = roomOrigin(r)
        if not sqAt(x - 1, y - 1, 0) or not sqAt(x + SIZE, y + SIZE, 0) then return false end
    end
    return true
end

local function build()
    for _, r in ipairs(ROOMS) do
        local x, y = roomOrigin(r)
        for xx = x - 1, x + SIZE do
            for yy = y - 1, y + SIZE do
                clearAllButFloor(sqAt(xx, yy, 0))
            end
        end
        for i = 0, SIZE - 1 do
            addWall(x + i, y, N_WALL, true)
            addWall(x + i, y + SIZE, N_WALL, true)
            addWall(x, y + i, W_WALL, false)
            addWall(x + SIZE, y + i, W_WALL, false)
        end
        for xx = x, x + SIZE - 1 do
            for yy = y, y + SIZE - 1 do
                getOrCreate(xx, yy, 1):addFloor(ROOF)
            end
        end
    end
    clearAllButFloor(sqAt(TRIGGER.x, TRIGGER.y, 0))
end

-- find the trigger wall by sprite name every time: after a reload the square and its objects are new
local function triggerWalls(sq)
    local found = {}
    for i = 0, sq:getObjects():size() - 1 do
        local o = sq:getObjects():get(i)
        if o:getSprite() and o:getSprite():getName() == N_WALL then table.insert(found, o) end
    end
    return found
end

local function toggleTrigger()
    local sq = sqAt(TRIGGER.x, TRIGGER.y, 0)
    if not sq then return false end
    local walls = triggerWalls(sq)
    if #walls > 0 then
        for _, o in ipairs(walls) do sq:RemoveTileObject(o) end
    else
        addWall(TRIGGER.x, TRIGGER.y, N_WALL, true)
    end
    return true
end

local function removeTrigger()
    local sq = sqAt(TRIGGER.x, TRIGGER.y, 0)
    if sq and #triggerWalls(sq) > 0 then toggleTrigger() end
end

local function stop()
    Events.OnTick.Remove(R.onTick)
    R.running = false
end

-- one state per phase; each runs once per tick
local S = {}

function S.load(st, p, now)
    if now - st.t < 6000 or not allRoomSquaresLoaded() then
        if now - st.t > 60000 then
            log("ABORT room squares did not load within 60 s")
            stop()
        end
        return
    end
    build()
    log("built " .. #ROOMS .. " rooms (" .. W_WALL .. " / " .. N_WALL .. ", roof " .. ROOF .. " on z=1)")
    st.phase, st.t = "rooms", now
end

function S.rooms(st, p, now)
    local n = roomsRecognized()
    if n < #ROOMS and now - st.t < 30000 then return end
    for _, r in ipairs(ROOMS) do
        local x, y = roomOrigin(r)
        local sq = sqAt(x + 1, y + 1, 0)
        log(string.format("room at %d,%d roomId=%s", x + 1, y + 1, sq:getRoom() and tostring(sq:getRoomID()) or "none"))
    end
    -- a world-generated object occasionally breaks one room; the race only needs most of them
    if n < #ROOMS - 2 then
        log("ABORT only " .. n .. "/" .. #ROOMS .. " rooms recognized")
        stop()
        return
    end
    log("rooms recognized " .. n .. "/" .. #ROOMS)
    st.ready = n
    st.phase, st.t = "far", now
    teleport(p, FAR.x, FAR.y)
    log(string.format("cycle %d/%d: teleported away to %d,%d, waiting %d ms", st.cycle + 1, R.CYCLES, FAR.x, FAR.y, R.FAR_MS))
end

function S.far(st, p, now)
    if now - st.t < R.FAR_MS then return end
    st.cycle = st.cycle + 1
    st.toggles = 0
    st.phase, st.t = "toggle", now
    teleport(p, A.x, A.y)
    log(string.format("cycle %d/%d: teleported back to %d,%d, toggling the wall at %d,%d every tick for %d ms",
        st.cycle, R.CYCLES, A.x, A.y, TRIGGER.x, TRIGGER.y, R.TOGGLE_MS))
end

function S.toggle(st, p, now)
    if now - st.t < R.TOGGLE_MS then
        if toggleTrigger() then st.toggles = st.toggles + 1 end
        return
    end
    removeTrigger()  -- leave the trigger square empty so every cycle starts the same
    log(string.format("cycle %d/%d: survived, toggles=%d rooms=%d/%d", st.cycle, R.CYCLES, st.toggles,
        roomsRecognized(), st.ready))
    if st.cycle >= R.CYCLES then
        log("DONE " .. st.cycle .. " cycles without a crash (not reproduced)")
        R.done = true
        stop()
        return
    end
    st.phase, st.t = "far", now
    teleport(p, FAR.x, FAR.y)
    log(string.format("cycle %d/%d: teleported away to %d,%d, waiting %d ms", st.cycle + 1, R.CYCLES, FAR.x, FAR.y, R.FAR_MS))
end

function R.onTick()
    local p = getPlayer()
    if not p then return end
    local st = R.state
    S[st.phase](st, p, getTimestampMs())
end

function R.start()
    if R.running then
        log("already running")
        return
    end
    if isClient() or isServer() then
        log("single player only")
        return
    end
    local p = getPlayer()
    if not p then
        log("no player; start a single-player game first")
        return
    end
    R.running, R.done = true, false
    R.state = { phase = "load", t = getTimestampMs(), cycle = 0 }
    log("START game " .. tostring(getCore():getVersion()) .. string.format(", cycles=%d farMs=%d toggleMs=%d", R.CYCLES, R.FAR_MS, R.TOGGLE_MS))
    if math.floor(p:getX()) ~= A.x or math.floor(p:getY()) ~= A.y then
        teleport(p, A.x, A.y)
        log(string.format("teleported to the start point %d,%d", A.x, A.y))
    end
    Events.OnTick.Add(R.onTick)
end

if debugScenarios == nil then debugScenarios = {} end
debugScenarios.Repro102213 = {
    name = "Repro 102213 - stale player-built room",
    startLoc = { x = A.x, y = A.y, z = 0 },
    setSandbox = function()
        SandboxVars.Zombies = 6
        SandboxVars.ZombieConfig.PopulationMultiplier = 0.0
        SandboxVars.ZombieConfig.PopulationStartMultiplier = 0.0
    end,
    onStart = function() R.start() end,
}
