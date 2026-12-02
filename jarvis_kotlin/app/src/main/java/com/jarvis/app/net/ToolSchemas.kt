// 1:1 移植自 Andee（原 net.kuafuai.andee.net.ToolSchemas），只拷手机操作相关的
// 工具（看屏/点按/输入/设备/通讯录），其余（保险库/日历/会议/机器狗/笔记本/
// 待办/话题/情景）Jarvis 没有对应的执行器，不拷。工具描述一字未改，只改两处：
// 包名和 ScreenController 的 import；以及 get_screen_element 描述里一句
// “switch Andee”改成“switch Jarvis”（否则模型会让用户去设置里找一个不存在
// 的 Andee 无障碍服务）。Andee 许可证为 Apache-2.0 附加条件；本项目自用不外发。
package com.jarvis.app.net

import com.jarvis.app.screen.ScreenController
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手机操作工具的 JSON Schema 表：模型看到的工具名、描述、参数。
 * 描述是模型读的提示词，照 Andee 原样；`method` 是本机分发键（见分发器）。
 * 工具描述遵循的规则：模型绝不用手算坐标——有 e 编号就按 e 编号点，
 * 坐标（0-1000 相对值）只是树被藏时的兜底。
 */
object ToolSchemas {

    /**
     * Whether `get_screen_element` ships a screenshot alongside the element
     * list. False: when the list has content it already says what is tappable
     * and where, and the picture is pure token cost. The device still attaches
     * one on its own when the list comes back empty — see
     * `ScreenController.dumpUiTree`, the only case where the picture is the
     * only thing the brain has.
     */
    const val UI_TREE_WITH_SHOT_DEFAULT = false

    fun all(): JSONArray {
        val arr = JSONArray()
        for (t in TOOLS) arr.put(t)
        return arr
    }

    /**
     * The subset that may be advertised — everything except `localOnly`
     * tools. 本表里没有 localOnly 工具，所以与 all() 相同；留着是为以后
     * 加本地工具时不用改调用处。
     */
    fun forHub(): JSONArray {
        val arr = JSONArray()
        for (t in TOOLS) if (!t.optBoolean("localOnly", false)) arr.put(t)
        return arr
    }

    private val TOOLS: List<JSONObject> = listOf(
        tool(
            name = "get_screen_element",
            method = "screen.ui_tree",
            description = """
        [DEFAULT TOOL · FIRST CHOICE] Read the current screen as an OUTLINE of
        screen elements — one line per element, indented to show what contains
        what:
            e17|LinearLayout||[500,570]
              e18*|ImageView|#avatar|[62,523]
              e19*|TextView|好友3|[181,509]
              e20|TextView|这是第3条朋友圈的正文|[493,535]
              e24*|ImageView|#comment_btn|[950,621]
        `e17` is the element's number, `*` marks clickable, then class, label,
        and the element's center in 0-1000 RELATIVE coordinates (computed by
        the system, not by you).

        INDENTATION IS MEANING, and it is the answer to "which one". The lines
        indented under e17 are one post: that avatar, that name, that body and
        that comment button belong to 好友3 and to nobody else. Whenever a
        screen repeats a shape — a feed, a chat list, search results, a
        settings page — the control you want is NOT identified by its own line
        alone. Find the labeled line that names the row you want, then take
        the control from that line's OWN indent group. Never pair a name in
        one group with a button in another.

        The label column is the text, or the description, or — when an element
        has neither — the tail of its resource id with `#` in front, like
        `#comment_btn` above. A `#` value is an internal name, not words
        printed on the screen: use it to tell controls apart, never read it
        back to the user as if it were visible text.

        Whenever the goal is "find a control and tap / type / scroll / read
        on-screen text", call this tool first, then act on what it returned.

        HARD RULES:
        1) To tap an element from this list, use tap_screen_element with its
           e-number. NEVER re-compute coordinates from the bracket values or
           from a screenshot when an e-number exists.
        2) An icon button with no text and no description (Moments' comment
           bubble, an avatar, a photo) is identified by WHERE IT SITS, not by
           what it says. Read its indent group: the `#comment_btn` sitting
           under the line that says 好友3 IS 好友3's comment button, and
           tapping it by e-number is right even though you cannot name the
           icon. Only when two candidates inside the SAME group are
           indistinguishable do you need to see them — then call this tool
           again with with_shot=true: each line's [x,y] is a 0-1000 relative
           center, the same relative space as the screenshot, so the icon at
           image position (x,y) is the line with the nearest bracket
           coordinates. Then still tap by e-number, never by the coordinates
           you read off. A missing `*` does not mean "not a button": ad
           popups draw their ✕ as a bare `ImageView` line with no label and
           no `*`. If such a line sits where the screenshot shows the ✕, tap
           it by e-number — that beats aiming at it by grid cell.
        3) Chinese input: tap the input field FIRST (by e-number), then the
           VERY NEXT action must be type_text. Never re-tap the same input box
           before typing; the keyboard opens by itself.
        4) After an action, the response already tells you what the screen
           became: tap responses carry `after_shot` (image), `screen_changed`,
           and — when the tree is readable — `elements` (the POST-action
           element list with fresh e-numbers, plus `elements_hint`). Chain
           your next action straight from that; do NOT call this tool again
           just to "see the result" when the action response already carried
           it. Re-dump only when you need to scroll deeper or the response
           had no elements (self-drawn pane).
        5) Popups first: close splash ads / membership dialogs / update
           prompts / permission requests before continuing the task.

        [EMPTY LIST] nodes_useful = 0 means nothing on this pane carries a
        name. Read `nodes_total` to tell the two very different cases apart:

        - nodes_total = 0 as well: the pane draws its own pixels (mini-program,
          WebView article, game canvas) and there is no outline at all. The
          device has already attached a screenshot to THIS response
          (shot_auto): read that one, do not call take_screenshot for the same
          screen. Prefer back / home to exit and retry via a different route
          over blind coordinate taps. Blame the pane, not the app: the same
          app's native screens (chat list, tabs, settings) dump fine.

          The exception is worth watching for, and `hint` will tell you when
          it applies: if this SAME app gave you a real element list earlier in
          the session and is now returning zero nodes, that is not a self-drawn
          pane — a self-drawn pane still reports its containers. It means our
          accessibility connection went stale, which happens to WeChat in
          particular. You cannot fix it with a tool call. Ask the user, in
          plain words, to open 设置 → 无障碍 and switch Jarvis (this device's
          assistant, the floating ball) off and back on; it takes seconds and
          the element list comes back. Judge whether it is worth interrupting
          them — you can still tap by coordinate meanwhile — but do not silently
          keep dumping an app that has stopped answering.
        - nodes_total > 0: the elements are there, they are merely nameless.
          The outline still groups them and still gives every centre, so use
          it — match what you see in the attached screenshot against the
          indentation and tap the line sitting at that spot by e-number.
          A coordinate tap here is a downgrade, not a shortcut.

        `elements_dropped: N` means the screen carried more elements than fit
        and N of the least useful lines were cut, bottom-first. What you were
        given is complete and correctly grouped; scroll if what you want is
        not in it.

        e-numbers are only valid until the page changes — if
        tap_screen_element reports an unknown element, call this tool again
        for a fresh list.
    """.trimIndent(),
            required = emptyList(),
            props = mapOf(
                "verbose" to prop(
                    "boolean",
                    "Return the full nested JSON tree (debug only). The default outline carries the same structure for a third of the tokens — this is for a human reading a dump, not for you.",
                    default = false,
                ),
                "with_shot" to prop(
                    "boolean",
                    "Include a screenshot alongside the element outline. Default false: when the outline has content it already tells you what is tappable, where, and what belongs with what, so the picture costs tokens and adds nothing. Set it true only when you must judge the screen visually — two icons in the SAME indent group that you cannot tell apart by class or id, or a layout / color / render question. When the outline comes back EMPTY the device attaches a screenshot by itself (shot_auto), so never set this to work around an empty list.",
                    default = UI_TREE_WITH_SHOT_DEFAULT,
                ),
            ),
        ),
        tool(
            name = "tap_screen_element",
            method = "screen.tap_id",
            description = "[PREFERRED] Tap a screen element by its e-number from get_screen_element's element list — e.g. {\"eid\": \"e7\"}. The device resolves the number to that element's exact pixel center itself: no coordinate math, no scaling errors. Always tap e-numbers from the LATEST get_screen_element (the page may have changed since an older one; stale numbers fail loudly with 'unknown element' — that means re-dump, not guess).",
            required = listOf("eid"),
            props = mapOf(
                "eid" to prop("string", "Element number from the latest get_screen_element list, e.g. \"e7\"."),
            ),
        ),
        tool(
            name = "tap_by_coordinates",
            method = "screen.tap",
            description = """
        [LAST RESORT] Tap a point on the screen. Aim in ONE of two ways:

        1. **By grid cell + part** (preferred whenever you are looking at an
           image): {"cell": "D7", "part": "bottom-right"}. The cell is one of
           the aim grid drawn on the screenshot you were shown, columns A-H
           left to right, rows 1-12 top to bottom. The letters are printed
           along the TOP edge and the numbers down the LEFT edge, like a map's
           rulers — nothing is printed inside a cell, so the target is never
           covered. Follow the target's column up and its row left. Then `part`
           says which third of that cell the
           target is in, across and down: top-left, top, top-right, left,
           center, right, bottom-left, bottom, bottom-right (omit it for the
           centre). The device converts both to pixels itself; there is no
           arithmetic for you to do. A cell is too coarse to tap with on its
           own — always give the part unless the target fills the cell.
           If the target straddles two cells, pick the one holding most of it.
           For anything not clearly bigger than a cell (an icon, a ✕ close
           button, a small chip), CHECK FIRST: zoom_screen_region with the
           same cell and part shows a magenta crosshair exactly where this tap
           would land. On target → send this tap with the same arguments.
           Off target → aim off that magnified image: its labels are
           LOWERCASE and you must say so — {"cell": "d7", "part": "left",
           "on": "zoom"}. A lowercase label sent as if it were a full-screen
           cell will be about 120 units off.
           **On an app that hides its tree (get_screen_element came back empty
           / withheld — WeChat often does), zooming first is not optional**:
           a tap or long-press is refused unless its point lies inside a zoom
           taken after your last gesture. So the rhythm there is always
           zoom → tap, one zoom per screen.

        2. **By coordinate** {"x": …, "y": …} — RELATIVE 0-1000 integers
           ((0,0) top-left, (1000,1000) bottom-right; the device converts to real
           pixels for any screen size). With {"on": "zoom"} these numbers are
           0-1000 *within the last magnified image* instead of the whole screen,
           and the device maps them back — so you never add region.left or divide
           by scale_x yourself. Values outside 0-1000 are rejected, not clamped.

        Use this only when the target has no e-number: self-drawn panes
        (mini-program, WebView, game), images, pure-visual content. If a
        get_screen_element list exists for this screen, use tap_screen_element.

        When the app hides its element tree and your point lands on blank
        background right beside one small isolated shape (an icon, a "··"
        button), the device taps that shape's centre instead and says so with
        `snapped_from` / `snapped_to`. Check after_shot as usual — if the shape
        was not what you meant, aim again further away from it.
    """.trimIndent(),
            required = emptyList(),
            props = mapOf(
                "cell" to prop("string", "Grid cell of the image you aimed from, e.g. \"D7\" on a full screenshot or \"d7\" on a magnified one."),
                "part" to propEnum("Which part of that cell the target is in — one of nine thirds or, vertically, upper/lower between top/bottom. Omit for the centre.", ScreenController.PARTS),
                "x" to prop("integer", "X, 0 (left edge) to 1000 (right edge) — of the screen, or of the zoom image when on=\"zoom\"."),
                "y" to prop("integer", "Y, 0 (top edge) to 1000 (bottom edge) — of the screen, or of the zoom image when on=\"zoom\"."),
                "on" to propEnum("Which image x/y (or a lowercase cell) were read off. \"screen\" is the default.", listOf("screen", "zoom")),
            ),
        ),
        tool(
            name = "long_press_screen_element",
            method = "screen.long_press_id",
            description = "Long-press a screen element by its e-number from get_screen_element (context menus, drag handles, multi-select). Same freshness rule as tap_screen_element: latest dump only. Duration is fixed at ~600ms.",
            required = listOf("eid"),
            props = mapOf(
                "eid" to prop("string", "Element number from the latest get_screen_element, e.g. \"e12\"."),
            ),
        ),
        tool(
            name = "long_press_by_coordinates",
            method = "screen.long_press",
            description = "Hold a finger on a point for a set duration (context menus, drag handles). Aim exactly like tap_by_coordinates — by grid cell plus the third of it the target is in, {\"cell\": \"D7\", \"part\": \"bottom-right\"} (add on=\"zoom\" and use a lowercase label for a magnified image), or by RELATIVE 0-1000 coordinates, not pixels. Prefer long_press_screen_element when the target has an e-number.",
            required = emptyList(),
            props = mapOf(
                "cell" to prop("string", "Grid cell of the image you aimed from, e.g. \"D7\" on a full screenshot or \"d7\" on a magnified one."),
                "part" to propEnum("Which part of that cell the target is in — one of nine thirds or, vertically, upper/lower between top/bottom. Omit for the centre.", ScreenController.PARTS),
                "x" to prop("integer", "X, 0 (left edge) to 1000 (right edge) — of the screen, or of the zoom image when on=\"zoom\"."),
                "y" to prop("integer", "Y, 0 (top edge) to 1000 (bottom edge) — of the screen, or of the zoom image when on=\"zoom\"."),
                "on" to propEnum("Which image x/y (or a lowercase cell) were read off. \"screen\" is the default.", listOf("screen", "zoom")),
                "duration_ms" to prop("integer", "How long to hold, in milliseconds. Default 600.", default = 600),
            ),
        ),
        tool(
            name = "swipe_by_coordinates",
            method = "screen.swipe",
            description = "Swipe from one point to another: scroll lists, page carousels, drag things. To scroll a list DOWN (see more content below), swipe from a point near the BOTTOM UP to a point near the TOP — fingers move opposite to content. All coordinates are RELATIVE 0-1000 like tap_by_coordinates.\n\nBy default the finger stops at the end point before lifting, so the list moves about as far as the finger did and then stays put — no momentum. That makes the distance the control: to bring something 300 units further up into view, swipe 300 units.\n\n**To travel several screens, use `screens` — not `fling`.** {\"x1\":500,\"y1\":800,\"x2\":500,\"y2\":200,\"screens\":3} repeats one full-travel swipe three times, stops early if the list runs out, and answers with `screens_moved` — a NUMBER you can count with. That number is what lets you know where you are and how to come back; three screens down stays three screens down. `fling` gives you no such number: the system decides how far it coasts, so all you learn is \"something moved\". It also refuses the 7th same-direction fling in a row, because chaining them is how a long list becomes a maze (measured: 21 flings hunting one old post, never once the right place). Use fling only where a gesture has to be inertial — a carousel, a canvas — and look at the return before flinging again.",
            required = listOf("x1", "y1", "x2", "y2"),
            props = mapOf(
                "x1" to prop("integer", "Start X, 0 (left) to 1000 (right)."),
                "y1" to prop("integer", "Start Y, 0 (top) to 1000 (bottom)."),
                "x2" to prop("integer", "End X, 0 (left) to 1000 (right)."),
                "y2" to prop("integer", "End Y, 0 (top) to 1000 (bottom)."),
                "duration_ms" to prop("integer", "How long the finger takes to travel, in ms. Default 300.", default = 300),
                "screens" to prop("integer", "How many full finger-travels to repeat in ONE call (1..10). Stops early at the end of the list and reports screens_moved. Use this instead of fling whenever you want to go further than one screen."),
                "fling" to prop("boolean", "Lift while still moving so the list coasts. Distance is the system's to decide and is not reported — prefer `screens`. Default false.", default = false),
            ),
        ),
        tool(
            name = "type_text",
            method = "screen.type",
            description = "Type text into the CURRENTLY FOCUSED input field (tap the field first — by e-number — then call this as the very next action; the keyboard opens by itself, do not re-tap the field). Existing content is REPLACED, not appended. Does not press Enter/Send — use submit_input for that.\n\nWhen a tap opened an input bar by itself — a reply/comment box sliding up with the keyboard (WeChat Moments 评论, a chat's reply bar) — the field is ALREADY focused: call this straight away, without tapping the field. On an app that hides its element tree this matters double: the input strip above the keyboard is thin and sits right on top of the post or message below it, so a tap aimed at it by grid cell lands on that content instead and opens it. This tool does not need the tree — it types through the editor's own input connection — so `performed: true` with the text read back is proof it went into the box.",
            required = listOf("text"),
            props = mapOf(
                "text" to prop("string", "The text to enter."),
                // Andee 名字传进来的 id（资源 id）：路由同时认 id 与 nodeId，
                // schema 里原来只声明了 nodeId，id 一直漏着——第 118 批补上。
                "id" to prop("string", "Resource id of the input field (Andee-style). Omit to type into the focused field; FoneClaw callers pass nodeId instead."),
            ),
        ),
        tool(
            name = "submit_input",
            method = "screen.submit_input",
            description = "Submit the currently focused input by firing its IME action (Enter / Send / Search / Next / Done — whichever the field was set up for). Typical uses: send a chat message after type_text, run a search. Use this instead of trying to press a keyboard Enter key — Android delivers 'Enter/Send' through this action, not a raw keystroke.\n\nIt works only when the field itself declares a send/search action; many comment and reply boxes do not and send only from their own button (WeChat's comment box is one — this errors there, and that is the answer, not a fault). In that case tap the app's Send/发送 button — and on an app that hides its tree, zoom_screen_region on that button FIRST and tap with on=\"zoom\": the button sits in a thin strip right on top of the content below, and the device refuses a plain grid-cell tap right after typing there.",
            required = emptyList(),
            props = emptyMap(),
        ),
        tool(
            name = "wait_for_screen",
            method = "screen.wait",
            description = "Wait for the screen to finish loading, then observe it. Use this after anything that starts a load — tapping a link, submit_input, launch_app — instead of calling get_screen_element straight away and reading a half-drawn page. It returns the SAME element outline get_screen_element gives you, plus a screenshot, captured after the wait: you already have the fresh state, so do NOT follow it with get_screen_element. One call waits at most 20 seconds (the request itself times out at 30). Ask for what the page plausibly needs — 2-3s for an in-app screen, 5-10s for a slow site or a cold app start.\n\nSomething genuinely slow — a cold app start, an upload, a video that has to transcode — can need more than one wait, and that is fine. But each repeat MUST ASK FOR MORE TIME THAN THE LAST ONE: climb 3 → 5 → 10 → 20, and never send the same number twice in a row. Two reasons, and the second one is fatal: what was not ready after 5s deserves better than another 5s, and a run of calls with byte-identical arguments trips the loop guard, which kills the WHOLE TASK — not just the wait. Sending seconds=10 over and over is the most common way to lose a long job.\n\nEvery wait has to earn its place: read what came back before deciding to wait again. If the outline changed at all, the page is alive — carry on, don't wait more. If you have already climbed to 20s and the screen is still identical, it is not loading, it is stuck or blocked on something (a dialog, a login, no network) — report that or change route. Never wait just to pass time.",
            required = listOf("seconds"),
            props = mapOf(
                "seconds" to prop("number", "How long to wait before looking, in seconds. Values above 20 are reduced to 20; the result reports the time actually waited. On a repeat wait for the same screen this number must be larger than the one you just used."),
            ),
        ),
        tool(
            name = "zoom_screen_region",
            method = "screen.look_region",
            description = """
        [PRECISION AIMING · SCREEN, NOT CAMERA] Despite the method name,
        this is a magnified capture of a screen REGION and has nothing to
        do with the physical camera (camera_turn). A magnified look at ONE region of the screen —
        4x the pixel density of a full screenshot around wherever you point.

        Use it to CHECK an aim before tapping anything not clearly bigger
        than a grid cell (an icon, a ✕ close button, a small chip): pass the
        cell and part you were about to tap — {"cell": "D9", "part":
        "bottom-right"} — and you get a magnified view two cells each way,
        centred on that point, with a RED CROSSHAIR exactly where the tap
        would land. Crosshair on the target → tap with the same cell and
        part. Off it → aim off this image instead (below). Targets often sit
        right on a grid line; this view is centred on the aim, so they are
        never cut in half.

        The other form is x/y marking the region's CENTER plus w/h for its
        size (try 200x300 for one control, 400x600 for a card) — a plain
        magnified look, no crosshair. All four are 0-1000 of the WHOLE SCREEN,
        never pixels of an image you were shown: a screenshot arrives
        downscaled (often ~576 wide as you see it), so a position measured in
        its pixels is the wrong number here. Read the position off the grid
        instead — cell D is 375-500 across, row 7 is 500-583 down, each column
        125 wide and each row ~83 tall — or simply use the cell form above,
        which needs no numbers at all. Every zoom reports the screen rectangle
        it actually showed (`region`); if that is not where you meant to look,
        your numbers were in the wrong space.

        This image is a magnified region, and it carries the SAME 8x12 grid in
        LOWERCASE (a1..h12), labels at each cell's centre, so a label read off
        it can never be confused with a cell of the full screen. Aim your tap
        straight from one of those labels: {"cell": "d7", "part": "top",
        "on": "zoom"} on tap_by_coordinates, and the device
        converts it — no arithmetic. (The old route still works and is
        equivalent: the response carries the region's screen bounds and
        scale_x/scale_y, and a point (px,py) read off the image maps to
        screen-relative (region.left + px/scale_x, region.top + py/scale_y).)

        After a tap that reported screen_changed=false, its miss_shot field
        is exactly this — aim your retry from that image.
    """.trimIndent(),
            required = emptyList(),
            props = mapOf(
                "cell" to prop("string", "Grid cell of the full screenshot you are about to tap, e.g. \"D7\". Replaces x/y/w/h."),
                "part" to propEnum("Which part of that cell — the same part you would tap. Omit for the centre.", ScreenController.PARTS),
                "x" to prop("integer", "Region center X, 0 (left) to 1000 (right) of the whole screen — not image pixels. Use instead of cell."),
                "y" to prop("integer", "Region center Y, 0 (top) to 1000 (bottom) of the whole screen — not image pixels. Use instead of cell."),
                "w" to prop("integer", "Region width in screen 0-1000 units, e.g. 200."),
                "h" to prop("integer", "Region height in screen 0-1000 units, e.g. 300."),
            ),
        ),
        tool(
            name = "take_screenshot",
            method = "screen.screenshot",
            description = """
        [FALLBACK · REQUIRES A REASON] Capture the current screen as a PNG
        (downscaled to 1280 on the long side — proportions preserved).

        Every screenshot taken with accessibility on arrives with an 8x12 AIM
        GRID drawn on it, labelled A1 (top-left) to H12 (bottom-right): letters
        along the top edge, numbers down the left edge, nothing inside a cell.
        This is the device's way of
        taking the arithmetic out of aiming: read the cell the target sits in
        and which third of it, and pass them straight to tap_by_coordinates as
        {"cell": "D7", "part": "bottom-right"} — no pixel measuring, no
        rescaling, nothing to get wrong. For anything not clearly bigger than a
        cell, first pass the same cell and part to zoom_screen_region: it shows
        a magenta crosshair where the tap would land, so you can confirm or re-aim
        off the magnified image (its grid is lowercase, and a lowercase label
        means "this was read off the zoom").

        **With accessibility off this is the one screen tool that still works**
        (through MediaProjection, once the user has allowed it) — and then the
        image arrives with NO grid, NO element list and no shot_id. Those three
        all exist to aim a tap, and there are no taps on that path: every other
        screen.* tool answers "accessibility is off". The response states which
        way in it used (`source`); on "media_projection" you may describe what
        you see and must not claim to have acted on it.

        Every screenshot now arrives WITH the current element list attached
        (`elements`, same e-numbers as get_screen_element) whenever the tree
        is readable. When it is attached: aim with tap_id(e) / type(id) from
        THAT list — system-computed and exact. The grid is for elements the
        list does not carry.

        Do NOT use this for finding controls, tapping buttons, or reading
        text — get_screen_element is cheaper and more precise. Only call it
        when:
        1) The content is inherently an image (photo/video/chart/CAPTCHA/map)
        2) get_screen_element returned an empty list (self-drawn pane:
           mini-program, WebView article, game canvas, Moments feed) AND you
           need a FRESH look — the empty response already carried a shot of
           that screen (shot_auto), so use this only after something changed.
           Read the shot and tap by grid cell. Prefer back /
           home over blind taps when unsure.
        3) A human-eye-level visual judgement is required
           (color, overlap, render bug).
        4) You must tell two elements apart by how they LOOK, and the element
           list alone cannot settle it (two unlabeled icons of the same
           class). Prefer get_screen_element with with_shot=true for this —
           it keeps the list and the picture in one response, in one screen
           state. Reach for this tool only when you already hold a current
           list and just need the pixels.

        Never use a screenshot as a "let me take a look first" exploration
        step. After tapping from a screenshot, verify the outcome (fresh
        screenshot or get_screen_element) before assuming it worked.

        A magenta ring with a small caption like "tap 500,500" or "hold 240,880"
        is NOT part of the app — it is where YOUR last tap / long-press
        actually landed, drawn by the device and kept on screen for a few
        seconds. Likewise the grid lines and their A1..H12 labels. Read the
        ring as ground truth for where a number you sent turned out to be on
        this display. Most useful after tap_screen_element (where you never knew the
        pixel location) and after a tap that seemed to do nothing — a ring
        sitting beside the button is a different problem from a ring on a
        button that did not respond.

        YOUR OWN BALL IS NEVER IN A SCREENSHOT. The device hides its floating
        ball and every card of its own for the instant of capture, and moves
        the ball aside when a tap would land under it. So a round shape, a
        face or a blue character in the picture belongs to the app — an
        avatar, a sticker, an article's cover image — and is never you, and
        never something covering a button. If a button seems hidden, scroll
        it into a clearer spot; do not route around the ball.
    """.trimIndent(),
            required = emptyList(),
            props = emptyMap(),
        ),
        tool(
            name = "system_action",
            method = "screen.global",
            description = "Trigger an Android system-level navigation action. Use 'back' to dismiss the current screen (also the recommended way to escape a stuck self-drawn page), 'home' to return to the launcher, 'recents' to open the task switcher, 'notifications' to pull down the shade, 'quick_settings' to open toggles. This has nothing to do with keyboard keys — for the on-screen keyboard's Enter / Send / Search use submit_input; to type any character use type_text.",
            required = listOf("action"),
            props = mapOf(
                "action" to propEnum("Which system action to trigger.", listOf("back", "home", "recents", "notifications", "quick_settings")),
            ),
        ),
        // 第 118 批：FoneClaw 名字 system_panel_open，与 system_action 同一个
        // 工具（screen.global）：只开通知栏或快捷设置两块面板，别的不开。
        tool(
            name = "system_panel_open",
            method = "screen.global",
            description = "FoneClaw 名字：打开一块系统面板（与 system_action 同一个工具）。panel=notifications 拉下通知栏，quick_settings 打开快捷设置开关。别的系统动作（返回/主页/最近任务）用 system_action。",
            required = listOf("panel"),
            props = mapOf(
                "panel" to propEnum("要打开的面板。", listOf("notifications", "quick_settings")),
            ),
        ),
        tool(
            name = "device_network_status",
            method = "device.connectivity",
            description = "Check whether the device is online and how: returns online (true/false), type (wifi / cellular / ethernet / none), validated (did the connection pass a connectivity check — connected does not always mean online), metered (is this a metered connection, e.g. mobile data). Use before anything that needs the internet, or to answer \"are you connected?\".",
            required = emptyList(),
            props = emptyMap(),
        ),
        tool(
            name = "list_installed_apps",
            method = "device.apps",
            description = "List the launchable apps installed on the device (label + package name) — what a person means by \"what apps are on this tablet\", not the hidden system packages. Useful for \"is X installed?\", \"open something that can do Y\" (find the app, then launch it via the launcher).",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "get_location",
            method = "device.location",
            description = "Get the device's current GPS location: lat, lng, accuracy in meters, and the fix time. Fresh fix takes a few seconds outdoors; indoors it falls back to a cached one (check age_ms). If the app lacks location permission the result says so with a hint — ask the user to grant it once, then retry. Don't call repeatedly in a loop.",
            required = emptyList(),
            props = mapOf(
                "timeout_ms" to prop("integer", "Max wait for a fresh fix. Default 8000.", default = 8000),
            ),
        ),
        tool(
            name = "get_step_count",
            method = "device.steps",
            description = "Read the hardware step counter: steps since last reboot (cumulative, not per-day — say so when reporting). Needs the 'physical activity' permission; if missing the result explains how to get it. Tablets carried in a bag count too.",
            required = emptyList(),
            props = mapOf(
                "timeout_ms" to prop("integer", "Max wait for a sensor reading. Default 3000.", default = 3000),
            ),
        ),
        tool(
            name = "device_battery_status",
            method = "device.battery",
            description = "Battery status: percent, charging (bool), plugged (none / usb / ac / wireless), power_save (is battery saver on). Cheap to call any time.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "launch_app",
            method = "device.launch",
            description = "Launch an app by package name (preferred, e.g. 'com.tencent.mm') or by display label (e.g. '微信' — exact match, use list_installed_apps to find it). Direct launch intent, no screen-tapping needed.",
            required = emptyList(),
            props = mapOf(
                "pkg" to prop("string", "Package name, e.g. 'com.tencent.mm'."),
                "label" to prop("string", "Display label, e.g. '微信'. Used only if pkg is omitted."),
            ),
        ),
        tool(
            name = "set_volume",
            method = "device.volume",
            description = "Read or set media volume (0..max). Omit level/mute to just read the current state.",
            required = emptyList(),
            props = mapOf(
                "level" to prop("integer", "Target volume 0..max. Omit to read only."),
                "mute" to prop("boolean", "true=mute, false=unmute. Omit to leave as-is."),
            ),
        ),
        tool(
            name = "set_brightness",
            method = "device.brightness",
            description = "Read or set screen brightness (1..255). Omit the value to read. Writing needs the WRITE_SETTINGS special grant — the result says so if missing.",
            required = emptyList(),
            props = mapOf(
                "brightness" to prop("integer", "1..255. Omit to read only."),
            ),
        ),
        tool(
            name = "open_url",
            method = "device.open_url",
            description = "Open a URL with the right app: http(s)→browser, tel:→dialer, geo:→map, mailto:→email. Ask the user before opening anything they didn't explicitly request.",
            required = listOf("url"),
            props = mapOf(
                "url" to prop("string", "Full URL including scheme, e.g. 'https://example.com' or 'tel:10086'."),
            ),
        ),
        tool(
            name = "set_alarm",
            method = "device.alarm",
            description = "Set a system alarm (hands off to the clock app, skip-UI). Hour/minute in 24h local time.",
            required = listOf("hour", "minute"),
            props = mapOf(
                "hour" to prop("integer", "0-23."),
                "minute" to prop("integer", "0-59."),
                "message" to prop("string", "Alarm label."),
            ),
        ),
        // 第 118 批：FoneClaw 名字 alarm_set_alarm，与 set_alarm 同一个工具
        // （device.alarm）：把闹钟交给系统时钟应用设，不在 Jarvis 里响铃。
        tool(
            name = "alarm_set_alarm",
            method = "device.alarm",
            description = "FoneClaw 名字：设一个系统闹钟（与 set_alarm 同一个工具）。交给系统时钟应用设，小时/分钟是 24 小时制本地时间。",
            required = listOf("hour", "minute"),
            props = mapOf(
                "hour" to prop("integer", "0-23."),
                "minute" to prop("integer", "0-59."),
                "message" to prop("string", "Alarm label."),
            ),
        ),
        tool(
            name = "device_facts",
            method = "device.facts",
            description = "Hardware facts: model, brand, Android version, RAM total/available, storage total/available.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "read_sensors",
            method = "device.sensors",
            description = "One-shot environment read: light_lux (room brightness — 0 dark, >300 bright) and accelerometer (was the tablet just moved/picked up).",
            required = emptyList(),
            props = mapOf(
                "timeout_ms" to prop("integer", "Per-sensor wait. Default 1500.", default = 1500),
            ),
        ),
        tool(
            name = "contacts_list",
            method = "device.contacts",
            description = "Search the contact book by name (fuzzy) or phone number (digits, e.g. a tail of the number). Returns name + phone. Omit query to list the first 20. Needs Contacts permission; the result says how to get it if missing.",
            required = emptyList(),
            props = mapOf(
                "query" to prop("string", "Name or phone number to search for. Omit to list."),
                "limit" to prop("integer", "Max contacts to return. Default 20.", default = 20),
            ),
        ),
        tool(
            name = "phone_dial",
            method = "device.dial",
            description = "Dial a number or a contact: open the dialer with the number filled in (direct=false, safe default) or place the call directly (direct=true — dials out immediately, no extra confirmation). Give exactly one of number and contactName; a contactName that matches several contacts stops and asks the user to pick one.",
            required = emptyList(),
            props = mapOf(
                "number" to prop("string", "Phone number."),
                "contactName" to prop("string", "Contact name to dial. Use instead of number."),
                "direct" to prop("boolean", "true = call immediately; false/omit = open dialer for the user to press call.", default = false),
            ),
        ),
        tool(
            name = "call_log_list",
            method = "device.call_log",
            description = "Recent calls: name/number, incoming/outgoing/missed, time, duration. Filter by type; limit caps the rows (default 20). Needs Call log permission.",
            required = emptyList(),
            props = mapOf(
                "type" to propEnum("Which calls: all, incoming, outgoing, or missed.", listOf("all", "incoming", "outgoing", "missed")),
                "limit" to prop("integer", "Max calls to return. Default 20.", default = 20),
            ),
        ),
        tool(
            name = "sms_list",
            method = "device.sms.list",
            description = "Query SMS on this device, newest first. Classic use: fetch the verification code that just arrived. Filters: box (inbox/sent/all), keyword (searches the body), address (exact sender number), contact (sender by contact name), threadId (one conversation, from an earlier sms_list result). includeBody=false lists senders and times only. Returns the messages plus a per-sender count. Needs SMS permission.",
            required = emptyList(),
            props = mapOf(
                "box" to propEnum("Which box: inbox (default), sent, or all.", listOf("inbox", "sent", "all")),
                "keyword" to prop("string", "Search the message body for this text."),
                "address" to prop("string", "Exact sender phone number to filter by."),
                "contact" to prop("string", "Sender by contact name (resolved to their numbers)."),
                "threadId" to prop("string", "One conversation thread, from an earlier sms_list result."),
                "includeBody" to prop("boolean", "Include the message text. Default true.", default = true),
            ),
        ),
        tool(
            name = "send_sms",
            method = "device.sms.send",
            description = "Send an SMS directly (SmsManager, no draft, no extra tap). SENSITIVE: only when the user explicitly asked to send THIS text to THIS number. Say what you're about to send before sending if there is any doubt. Needs SMS permission.",
            required = listOf("number", "body"),
            props = mapOf(
                "number" to prop("string", "Recipient phone number."),
                "body" to prop("string", "Message text."),
            ),
        ),
        // 第 118 批：FoneClaw 名字 send_to_sms_message，与 send_sms 同一个工具
        // （device.sms.send）。Jarvis 是直接发（SmsManager），不走草稿、不用
        // 再点发送——这是用户 2026-12-02 定下的行为，跟目录的草稿+点发送不一样。
        tool(
            name = "send_to_sms_message",
            method = "device.sms.send",
            description = "FoneClaw 名字：直接发一条短信（与 send_sms 同一个工具）。SmsManager 直接发，不开草稿、不等点发送。只在用户明确要求发这条内容给这个号码时用；有疑问先把要发的内容说出来。需要短信权限。",
            required = listOf("number", "body"),
            props = mapOf(
                "number" to prop("string", "Recipient phone number."),
                "body" to prop("string", "Message text."),
            ),
        ),
        tool(
            name = "contacts_create",
            method = "device.contacts.create",
            description = "Create a device-local contact directly (no Contacts app opened). displayName is required; give at least one of phoneNumber and emailAddress. If the number or email already exists, nothing is created — the result says so. Needs Contacts permission (read + write).",
            required = listOf("displayName"),
            props = mapOf(
                "displayName" to prop("string", "Contact name."),
                "phoneNumber" to prop("string", "Phone number."),
                "emailAddress" to prop("string", "Email address."),
            ),
        ),
        tool(
            name = "device_health_check",
            method = "device.health_check",
            description = "One compact health snapshot: memory, storage, battery, and network in a single call. No settings are changed. Use for 'check the phone' / daily-brief style questions.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_memory_status",
            method = "device.memory",
            description = "Memory status: total/available GB, low-memory threshold, and whether the device is currently low on memory. No settings are changed.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_storage_status",
            method = "device.storage",
            description = "Internal storage status: total/available GB. No files are scanned or deleted.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        // 第 112 批：FoneClaw 备忘录工具（memo_* 六个，目录 1:1）。
        tool(
            name = "memo_create",
            method = "memo.create",
            description = "Create a user-visible local memo, note, or task record. Use when the user explicitly wants the content kept as a memo or actionable note. Title is optional (derived from the content when omitted). Do not use this to save or query assistant-managed user profile memory such as preferences, identity, relationships, or response style.",
            required = listOf("content"),
            props = mapOf(
                "title" to prop("string", "Memo title. Omit to auto-derive it from the content."),
                "content" to prop("string", "Memo content."),
                "tags" to prop("string", "Comma-separated tags. Omit for none."),
                "reminderAtMillis" to prop("integer", "Reminder time as epoch milliseconds. Omit when no reminder is wanted."),
            ),
        ),
        tool(
            name = "memo_list",
            method = "memo.list",
            description = "List user-visible local memo records. status can be active, done, archived, or all (default active). Do not use this to answer what the assistant remembers about the user, user profile preferences, or conversation history. An empty result means only that no matching local memos exist; it does not mean that no user profile memory exists.",
            required = emptyList(),
            props = mapOf(
                "status" to propEnum("Which memos: active, done, archived, or all. Default active.", listOf("active", "done", "archived", "all")),
                "limit" to prop("integer", "Max memos to return. Default 20.", default = 20),
            ),
        ),
        tool(
            name = "memo_search",
            method = "memo.search",
            description = "Search user-visible local memos by keyword in title, content, or tags. status can be active, done, archived, or all (default active). Do not use this to search assistant-managed user profile memory or conversation history. An empty result describes only the local memo store.",
            required = listOf("keyword"),
            props = mapOf(
                "keyword" to prop("string", "Keyword to search for."),
                "status" to propEnum("Which memos: active, done, archived, or all. Default active.", listOf("active", "done", "archived", "all")),
                "limit" to prop("integer", "Max memos to return. Default 20.", default = 20),
            ),
        ),
        tool(
            name = "memo_update",
            method = "memo.update",
            description = "Update a local memo by id. Search/list memos first when the user describes the target in natural language, and pass known target details with the changed fields. Blank title/content/tags keep existing values. status must be active, done, or archived when given. reminderAtMillis replaces the reminder when > 0; clearReminder=true clears it.",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("integer", "Memo id, from an earlier memo_list / memo_search result."),
                "title" to prop("string", "New title. Blank keeps the old one."),
                "content" to prop("string", "New content. Blank keeps the old one."),
                "tags" to prop("string", "New comma-separated tags. Blank keeps the old ones."),
                "status" to propEnum("New status: active, done, or archived.", listOf("active", "done", "archived")),
                "reminderAtMillis" to prop("integer", "New reminder time as epoch milliseconds. Ignored unless > 0."),
                "clearReminder" to prop("boolean", "true = clear the reminder. Default false.", default = false),
            ),
        ),
        tool(
            name = "memo_delete",
            method = "memo.delete",
            description = "Soft-delete a local memo by id (moves it to archived — the row stays and can still be listed with status=archived or all). Search/list memos first when the user describes the target in natural language so the target id/title is known.",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("integer", "Memo id, from an earlier memo_list / memo_search result."),
            ),
        ),
        tool(
            name = "memo_mark_done",
            method = "memo.mark_done",
            description = "Mark a local memo as done (done=true) or back to active (done=false) by id.",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("integer", "Memo id, from an earlier memo_list / memo_search result."),
                "done" to prop("boolean", "true = done, false = back to active. Default true.", default = true),
            ),
        ),
        // 第 118 批：FoneClaw 长期记忆工具（memory_* 四个，目录 1:1）。记的是
        // 大脑自己的长期记忆（jarvis_memories 表），不是备忘录：存进去的条目
        // 下次对话大脑会按相关性读回来。只记用户明确说过、或明确让记的事实，
        // 不要编造；删、改只按 [#id] 来，不要猜 id。
        tool(
            name = "memory_add",
            method = "memory.add",
            description = "Save one long-term memory about the user (a fact, preference, or profile detail) into the assistant's own memory store. The brain reads matching memories back in later conversations by relevance. Only store facts the user stated or explicitly asked to remember — never invent a memory. kind=relationship_context is for facts about a person (give contactQuery + relationshipRole); anything else is a plain memory.",
            required = listOf("content"),
            props = mapOf(
                "content" to prop("string", "The memory itself, one fact in one sentence."),
                "kind" to propEnum("What kind of memory. general = plain fact; fact = data; preference = a habit or liking; profile = who the user is; relationship_context = a fact about a person. Default general.", listOf("general", "fact", "preference", "profile", "relationship_context")),
                "contactQuery" to prop("string", "kind=relationship_context 时必填：联系人是谁（名字或号码）。"),
                "relationshipRole" to prop("string", "kind=relationship_context 时可填：这个人跟用户的关系，如 老婆、女儿、同事。"),
                "expiresAt" to prop("string", "Optional expiry: yyyy-MM-dd (e.g. 2027-06-01) or epoch milliseconds. Omit for permanent."),
            ),
        ),
        tool(
            name = "memory_batch",
            method = "memory.batch",
            description = "Apply several memory changes (1-32) in one transaction: adds, removes, and replaces. All changes are validated first; if any one is bad, nothing is applied. Each target id is used at most once per batch. Report the total count afterwards.",
            required = listOf("operations"),
            props = mapOf(
                "operations" to prop("string", "JSON array of changes, each {op: add|remove|replace, id?, content?, kind?, contactQuery?, relationshipRole?, expiresAt?, clearExpiry?}. add needs content; replace needs id + content; remove needs id."),
            ),
        ),
        tool(
            name = "memory_remove",
            method = "memory.remove",
            description = "Delete one long-term memory by its [#id]. The id comes from a memory the brain has already shown (injected memories carry [#id]); do not guess an id. Deleting is permanent.",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("integer", "Memory id, the [#number] from an injected memory."),
            ),
        ),
        tool(
            name = "memory_replace",
            method = "memory.replace",
            description = "Replace one long-term memory (by [#id]) with new full text. kind/contact/role left empty keep the old entry's values; expiresAt and clearExpiry both left out keep the old expiry. The id comes from a memory the brain has already shown; do not guess an id.",
            required = listOf("id", "content"),
            props = mapOf(
                "id" to prop("integer", "Memory id, the [#number] from an injected memory."),
                "content" to prop("string", "The full replacement text."),
                "kind" to propEnum("New kind, or omit to keep the old one.", listOf("general", "fact", "preference", "profile", "relationship_context")),
                "contactQuery" to prop("string", "kind=relationship_context 时必填：联系人是谁。"),
                "relationshipRole" to prop("string", "kind=relationship_context 时可填：这个人跟用户的关系。"),
                "expiresAt" to prop("string", "New expiry: yyyy-MM-dd or epoch milliseconds. Omit to keep the old expiry."),
                "clearExpiry" to prop("boolean", "true = drop the expiry (keep forever). Default false.", default = false),
            ),
        ),
        // 第 118 批：FoneClaw 语音备忘工具（voice_memo_* 两个，目录 1:1）。读/改
        // 的是语音纪要存下来的备忘（内容是摘要/章节/全文三段式，录音转写在全文
        // 里）。改的是整理后的文字，不重转写录音；Jarvis 不做说话人区分，句
        // 子也没有单独索引，改章节用 chapterEdits 按序号改。
        tool(
            name = "voice_memo_read",
            method = "voice_memo.read",
            description = "Read a voice memo (a voice note saved by the voice-note feature: summary + numbered chapters + full transcript). Omit memoId to read the latest one. Returns the memo id, its revision number (pass it back unchanged to voice_memo_update), summary, chapters, and the transcript (first 3000 chars + total length).",
            required = emptyList(),
            props = mapOf(
                "memoId" to prop("integer", "Memo id. Omit to read the latest voice memo.", default = 0),
            ),
        ),
        tool(
            name = "voice_memo_update",
            method = "voice_memo.update",
            description = "Update a voice memo's organized text. revision must match the number voice_memo_read returned — a mismatch reports a conflict and changes nothing (read again, then merge). summary replaces the summary, keyPoints replaces the chapters, actionItems replaces the to-do section, navigationPlaces replaces the places section, chapterEdits edits single chapters by 1-based number. Fields left out are untouched. Only the organized text changes; the audio is not re-transcribed.",
            required = listOf("revision"),
            props = mapOf(
                "memoId" to prop("integer", "Memo id. Omit to update the latest voice memo.", default = 0),
                "revision" to prop("integer", "Revision number from voice_memo_read, passed back unchanged."),
                "summary" to prop("string", "New summary text (replaces the whole summary section)."),
                "keyPoints" to prop("string", "JSON array of strings: new chapter list (replaces all chapters)."),
                "actionItems" to prop("string", "JSON array of strings: new to-do list (replaces the to-do section)."),
                "navigationPlaces" to prop("string", "JSON array of strings: new places list (replaces the places section)."),
                "chapterEdits" to prop("string", "JSON array of {index, text}: edit single chapters by 1-based number, e.g. [{\"index\": 2, \"text\": \"new text\"}]."),
            ),
        ),
        // 第 113 批：FoneClaw 邮件工具（mail_* 六个，目录 1:1；只走 IMAP/SMTP，
        // 不做 POP3）。账号存在本机，密码加密后存；accountId 留空用默认账号。
        tool(
            name = "mail_account_list",
            method = "mail.account_list",
            description = "List configured mail accounts. Leave query empty to list all accounts. When query is provided, matching priority is account id, email, alias, then fuzzy alias or email. If no account matches a Gmail address query, the result includes providerSetupGuide with the complete non-secret IMAP, SMTP, and username fields to carry unchanged into mail_account_save; ask the user only for the remaining app password.",
            required = emptyList(),
            props = mapOf(
                "query" to prop("string", "Account id, email, or alias to match. Empty lists all accounts."),
            ),
        ),
        tool(
            name = "mail_account_save",
            method = "mail.account_save",
            description = "Test both the receiving server (IMAP) and SMTP, and save the mail account only when both succeed. Call this as soon as every required configuration field is available. Required: email and password (an app password for Gmail/QQ/163, not the login password). For Gmail addresses the server settings are preset (imap.gmail.com:993 SSL, smtp.gmail.com:587 STARTTLS); other providers need imapHost/imapPort/smtpHost/smtpPort. This operation requires user approval.",
            required = listOf("email", "password"),
            props = mapOf(
                "email" to prop("string", "Mail address, also used as the account id and default username."),
                "password" to prop("string", "App password for this mail account (Gmail/QQ/163 need an app-specific password, not the login password). Stored encrypted on the device."),
                "alias" to prop("string", "Display name for this account. Omit for none."),
                "imapHost" to prop("string", "IMAP server host. Omit for Gmail (preset imap.gmail.com)."),
                "imapPort" to prop("integer", "IMAP server port. Default 993 for SSL. Omit for Gmail preset.", default = 993),
                "imapSsl" to prop("boolean", "true = IMAP over SSL (port 993). Default true.", default = true),
                "smtpHost" to prop("string", "SMTP server host. Omit for Gmail (preset smtp.gmail.com)."),
                "smtpPort" to prop("integer", "SMTP server port. Default 587 for STARTTLS. Omit for Gmail preset.", default = 587),
                "smtpSsl" to prop("boolean", "true = SMTP over SSL (port 465); false = STARTTLS (port 587). Default false.", default = false),
                "username" to prop("string", "Login username. Omit to use the email address."),
                "isDefault" to prop("boolean", "true = make this the default account. Default false (the first account becomes default automatically).", default = false),
            ),
        ),
        tool(
            name = "mail_list",
            method = "mail.list",
            description = "List, filter, or search message summaries (IMAP only). Query searches subject, sender, recipients, and body. Use folder ALL once when the user requests both received and sent mail or does not limit direction; use INBOX or SENT only for an explicit single direction. Each result includes a preview of up to 500 characters and a messageRef for mail_read / mail_delete / reply / forward; do not read every full message after a completed list query. Leave accountId empty to use the only account or the unique default account.",
            required = emptyList(),
            props = mapOf(
                "accountId" to prop("string", "Account id or email. Empty uses the only/default account."),
                "folder" to propEnum("Which folder: ALL, INBOX, or SENT. Default ALL.", listOf("ALL", "INBOX", "SENT")),
                "query" to prop("string", "Keyword searched in subject, sender, recipients, and body."),
                "sender" to prop("string", "Filter by sender address or name."),
                "startLocalDateTime" to prop("string", "Only messages received at or after this time, yyyy-MM-dd HH:mm."),
                "endLocalDateTime" to prop("string", "Only messages received at or before this time, yyyy-MM-dd HH:mm."),
                "isRead" to prop("boolean", "true = read only, false = unread only. Omit for both."),
                "limit" to prop("integer", "Max messages to return. Default 20.", default = 20),
            ),
        ),
        tool(
            name = "mail_read",
            method = "mail.read",
            description = "Read one message from a messageRef returned by mail_list and mark it read on the server. Use this only when the user explicitly needs the full body, attachment metadata, or exact details absent from the mail_list preview; do not use it for every message merely to produce a list or batch summary. After the tool succeeds, summarize the message for the user in the same response.",
            required = listOf("messageRef"),
            props = mapOf(
                "accountId" to prop("string", "Account id or email. Empty uses the only/default account."),
                "messageRef" to prop("string", "Message reference from an earlier mail_list result (accountId|folder|uid)."),
            ),
        ),
        tool(
            name = "mail_send",
            method = "mail.send",
            description = "Send a new email, reply, reply all, or forward — sent directly, no draft step. Requires approval. Pass replyToRef to reply (uses the original sender and Re: subject when to/subject are empty) or forwardRef to forward (Fwd: subject, original quoted below). Attachments are local file paths.",
            required = listOf("to", "body"),
            props = mapOf(
                "accountId" to prop("string", "Account id or email. Empty uses the only/default account."),
                "to" to prop("string", "Recipient addresses, comma-separated. For a reply, empty means the original sender."),
                "cc" to prop("string", "Cc addresses, comma-separated."),
                "bcc" to prop("string", "Bcc addresses, comma-separated."),
                "subject" to prop("string", "Subject. Empty means Re:/Fwd: original subject for replies/forwards."),
                "body" to prop("string", "Message body text."),
                "replyToRef" to prop("string", "messageRef from mail_list to reply to."),
                "forwardRef" to prop("string", "messageRef from mail_list to forward."),
                "attachments" to prop("string", "Local file paths to attach, comma-separated. Files must exist on the device."),
            ),
        ),
        tool(
            name = "mail_delete",
            method = "mail.delete",
            description = "Move up to 20 exact messageRefs to trash, or permanently delete them only when the user explicitly requested permanent deletion. Never retry an uncertain result.",
            required = listOf("messageRefs"),
            props = mapOf(
                "accountId" to prop("string", "Account id or email. Empty uses the only/default account."),
                "messageRefs" to prop("string", "Comma-separated messageRefs from mail_list results (up to 20)."),
                "permanent" to prop("boolean", "true = permanently delete; false = move to trash. Default false.", default = false),
            ),
        ),
        // 第 113 批：FoneClaw 日历工具（calendar_* 七个，目录 1:1；系统
        // CalendarContract）。时间都用 yyyy-MM-dd HH:mm[:ss]（本机时区），
        // 不由模型算 epoch 毫秒；calendarId=0 = 全部日历（建日程时 = 主日历）。
        tool(
            name = "calendar_create_event",
            method = "calendar.create",
            description = "Create an Android calendar event. Both start and end are required. If no end time or duration can be determined from the request, ask for it; never invent a duration. Optional reminders default to 30 minutes. For an all-day event, set allDay=true and use local dates (start yyyy-MM-dd, end exclusive next-day yyyy-MM-dd). A user-provided place name is sufficient and should be passed directly as location. Use startLocalDateTime/endLocalDateTime in yyyy-MM-dd HH:mm[:ss] for user dates and relative dates; the tool will parse them in the device timezone. Do not create events from model-calculated epoch milliseconds. Use calendarId=0 unless the user explicitly selected a calendar id. After creation, use the tool result as the user-facing created time.",
            required = listOf("title", "startLocalDateTime", "endLocalDateTime"),
            props = mapOf(
                "title" to prop("string", "Event title."),
                "startLocalDateTime" to prop("string", "Start, yyyy-MM-dd HH:mm[:ss] (all-day: yyyy-MM-dd)."),
                "endLocalDateTime" to prop("string", "End, yyyy-MM-dd HH:mm[:ss] (all-day: exclusive next-day yyyy-MM-dd)."),
                "location" to prop("string", "Place name, passed directly as the location."),
                "description" to prop("string", "Event notes."),
                "calendarId" to prop("integer", "Target calendar id from calendar_list_calendars. 0 = primary calendar.", default = 0),
                "allDay" to prop("boolean", "true = all-day event. Default false.", default = false),
                "reminderMinutes" to prop("integer", "Reminder minutes before start. -1 = no reminder. Default 30.", default = 30),
            ),
        ),
        tool(
            name = "calendar_delete_event",
            method = "calendar.delete",
            description = "Delete one Android calendar event using an exact eventId from calendar_list_events or calendar_search_events. Identify the target by its returned title, time and location; ask the user to choose if ambiguous. Pass only eventId to this operation.",
            required = listOf("eventId"),
            props = mapOf(
                "eventId" to prop("integer", "Event id, from an earlier calendar_list_events / calendar_search_events result."),
            ),
        ),
        tool(
            name = "calendar_list_calendars",
            method = "calendar.list_calendars",
            description = "List writable Android calendars. Use this to let the user choose a calendar; do not assume that calendarId=1 is the local or target calendar.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "calendar_list_events",
            method = "calendar.list_events",
            description = "List Android calendar events in a concrete time range. Use for requests like today's schedule, tomorrow's schedule, existing events, or this week's events. Use startLocalDateTime/endLocalDateTime in yyyy-MM-dd HH:mm[:ss]; the tool parses them in the device timezone. Do not guess calendarId; use calendarId=0 to search all calendars unless the user explicitly selected a calendar id.",
            required = listOf("startLocalDateTime", "endLocalDateTime"),
            props = mapOf(
                "startLocalDateTime" to prop("string", "Range start, yyyy-MM-dd HH:mm[:ss]."),
                "endLocalDateTime" to prop("string", "Range end, yyyy-MM-dd HH:mm[:ss]."),
                "calendarId" to prop("integer", "Calendar id from calendar_list_calendars. 0 = all calendars.", default = 0),
            ),
        ),
        tool(
            name = "calendar_open_event",
            method = "calendar.open",
            description = "Open an Android calendar event detail page by event id. Search or list events first when the user describes an event in natural language. Do not guess event id.",
            required = listOf("eventId"),
            props = mapOf(
                "eventId" to prop("integer", "Event id, from an earlier calendar_list_events / calendar_search_events result."),
            ),
        ),
        tool(
            name = "calendar_search_events",
            method = "calendar.search",
            description = "Search Android calendar events by keyword in a concrete time range. Use before opening, updating, or deleting an event when the user describes the event by title or content. Use startLocalDateTime/endLocalDateTime in yyyy-MM-dd HH:mm[:ss]; the tool parses them in the device timezone. Do not guess calendarId; use calendarId=0 to search all calendars unless the user explicitly selected a calendar id.",
            required = listOf("keyword"),
            props = mapOf(
                "keyword" to prop("string", "Keyword searched in title, description, and location."),
                "startLocalDateTime" to prop("string", "Range start, yyyy-MM-dd HH:mm[:ss]. Omit for the past 7 days."),
                "endLocalDateTime" to prop("string", "Range end, yyyy-MM-dd HH:mm[:ss]. Omit for the next 90 days."),
                "calendarId" to prop("integer", "Calendar id from calendar_list_calendars. 0 = all calendars.", default = 0),
            ),
        ),
        tool(
            name = "calendar_update_event",
            method = "calendar.update",
            description = "Update an Android calendar event by id. Search/list events first when the user describes the target in natural language, and pass known target details with the changed fields. Do not guess calendarId or event id; search all calendars with calendarId=0 unless the user explicitly selected a calendar id. Blank text fields are ignored. Use blank startLocalDateTime/endLocalDateTime to keep existing times. Use yyyy-MM-dd HH:mm[:ss] for changed times. Use reminderMinutes=-2 to keep reminders, -1 to remove reminders, and >=0 to replace reminders.",
            required = listOf("eventId"),
            props = mapOf(
                "eventId" to prop("integer", "Event id, from an earlier calendar_list_events / calendar_search_events result."),
                "title" to prop("string", "New title. Blank keeps the old one."),
                "startLocalDateTime" to prop("string", "New start, yyyy-MM-dd HH:mm[:ss]. Blank keeps the old one."),
                "endLocalDateTime" to prop("string", "New end, yyyy-MM-dd HH:mm[:ss]. Blank keeps the old one."),
                "location" to prop("string", "New location. Blank keeps the old one."),
                "description" to prop("string", "New notes. Blank keeps the old one."),
                "calendarId" to prop("integer", "Move to this calendar id. 0 = keep the current calendar.", default = 0),
                "reminderMinutes" to prop("integer", "-2 = keep reminders, -1 = remove reminders, >=0 = replace. Default -2.", default = -2),
            ),
        ),
        // 第 114 批：FoneClaw 设备控制工具（Device Status & System Control
        // 剩余 47 个，目录 1:1；5 个状态工具第 110 批已做，system_panel_open
        // 已有 system_action 覆盖，不重复加）。
        tool(
            name = "alarm_modify_alarm",
            method = "device.alarm.modify",
            description = "Open the Android Clock alarms page so the user can modify an existing alarm. Android has no reliable public API for editing existing alarms, so this only navigates to the Clock app for manual editing. Call it for every separate modification request.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "bluetooth_connected_devices",
            method = "device.bluetooth.connected",
            description = "Return Bluetooth devices currently connected through public Android Bluetooth profiles (audio / headset) visible to normal apps.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "bluetooth_nearby_devices",
            method = "device.bluetooth.nearby",
            description = "Scan and return nearby Bluetooth devices (classic discovery + BLE scan). Devices without a readable name are hidden unless includeNameless is true. Needs Bluetooth scan and location permissions.",
            required = emptyList(),
            props = mapOf(
                "includeNameless" to prop("boolean", "Include devices without a readable name. Default false.", default = false),
            ),
        ),
        tool(
            name = "bluetooth_pair_device",
            method = "device.bluetooth.pair",
            description = "Start pairing with a Bluetooth device by MAC address (format AA:BB:CC:DD:EE:FF). This launches Android's normal bonding flow and may require user confirmation or PIN entry.",
            required = listOf("mac"),
            props = mapOf(
                "mac" to prop("string", "MAC address of the device, e.g. AA:BB:CC:DD:EE:FF."),
            ),
        ),
        tool(
            name = "bluetooth_paired_devices",
            method = "device.bluetooth.paired",
            description = "Return Bluetooth devices already paired with this Android device (name + MAC + type).",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "bluetooth_state",
            method = "device.bluetooth.state",
            description = "Return the current Bluetooth adapter state: on, off, turning_on, turning_off, or unknown. Read-only.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "close_bluetooth",
            method = "device.bluetooth.close",
            description = "Turn Bluetooth off. Normal apps cannot force this off on Android 13+; if the system refuses, the Bluetooth settings page is opened instead and the result says so honestly.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_app_activity_snapshot",
            method = "device.audit.activity",
            description = "Return a compact recent app activity snapshot from Android UsageStats (last 24 hours, by foreground time). Requires usage access; it is not a live background-process monitor.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_app_permission_audit",
            method = "device.audit.permissions",
            description = "Return a compact permission-risk audit for installed apps: which apps hold granted sensitive permission groups, ranked by group count. Risk is heuristic and based on declared/granted sensitive permission groups.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_app_sensitive_audit",
            method = "device.audit.sensitive",
            description = "Return compact sensitive app states: enabled accessibility services, notification listeners, device admins, overlay permission, battery optimization exemption, and Jarvis's own granted sensitive permission groups.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_hidden_app_check",
            method = "device.audit.hidden",
            description = "Return a compact heuristic check for user apps without launcher entries or with disabled components. This can flag suspicious apps, but legitimate service-only apps may appear too.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_time_status",
            method = "device.time",
            description = "Return the current Android system time zone and formatted local date-time. Set verifyWithNtp=true only when the system time is disputed or an online reference is required (NTP check against ntp1.aliyun.com, never changes the system clock).",
            required = emptyList(),
            props = mapOf(
                "verifyWithNtp" to prop("boolean", "Also check the time against an NTP server. Default false.", default = false),
            ),
        ),
        tool(
            name = "dnd_open_policy_access_settings",
            method = "device.dnd.policy_settings",
            description = "Open Android settings where the user can grant Do Not Disturb / Notification Policy access. Do not call this immediately after dnd_set_mode reports that it already opened the settings page.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "dnd_set_mode",
            method = "device.dnd.set",
            description = "Set Android Do Not Disturb mode: off (all pass), priority (priority only), alarms (alarms only), or none (total silence). If policy access is missing or Android rejects the write, this opens the system DND policy access/settings page.",
            required = listOf("mode"),
            props = mapOf(
                "mode" to propEnum("Do Not Disturb mode.", listOf("off", "priority", "alarms", "none")),
            ),
        ),
        tool(
            name = "dnd_status",
            method = "device.dnd.status",
            description = "Read Android Do Not Disturb policy access state and the current interruption filter. Read-only.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "flashlight_set_enabled",
            method = "device.flashlight.set",
            description = "Turn the Android flashlight on or off using the system camera torch API.",
            required = listOf("enabled"),
            props = mapOf(
                "enabled" to prop("boolean", "true = on, false = off."),
            ),
        ),
        tool(
            name = "flashlight_status",
            method = "device.flashlight.status",
            description = "Return whether the flashlight is available and the last known torch state. Read-only.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "flashlight_toggle",
            method = "device.flashlight.toggle",
            description = "Toggle the Android flashlight. If the current state is unknown, this turns it on.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "device_permission_status",
            method = "device.permission_status",
            description = "Check all current permissions and special-access capabilities of Jarvis itself (runtime permissions plus write-settings, Do Not Disturb, usage access, overlay, battery exemption, accessibility, notification listener). Use this when the user asks which Jarvis permissions are enabled, missing, limited, or available. This is a fresh read-only check; do not use app audit, notification-panel, or screen-reading tools as a substitute.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        // 第 118 批：FoneClaw 名字 foneclaw_permission_status，与
        // device_permission_status 同一个工具（device.permission_status）。
        tool(
            name = "foneclaw_permission_status",
            method = "device.permission_status",
            description = "FoneClaw 名字：查 Jarvis 自己的权限状态（与 device_permission_status 同一个工具）。运行时权限加特殊权限（写设置、勿扰、用量访问、悬浮窗、电池优化豁免、无障碍、通知监听）一次读完，只读不改。",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "open_bluetooth",
            method = "device.bluetooth.open",
            description = "Request Bluetooth to turn on. This first tries the public enable API, then falls back to Android's system confirmation UI when needed.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "system_settings_open_battery_optimization_entry",
            method = "device.settings.open_battery_optimization",
            description = "Open Android battery optimization settings. If appNameOrPackage is provided, open that app's detail page by package name or installed app label. If it cannot be resolved or opened, return failure and do not open another settings page. If empty, open the system battery optimization list/settings page.",
            required = emptyList(),
            props = mapOf(
                "appNameOrPackage" to prop("string", "Package name or installed app label. Omit to open the system battery optimization list."),
            ),
        ),
        tool(
            name = "system_settings_open_battery_saver_settings",
            method = "device.settings.open_battery_saver",
            description = "Open Android Battery Saver / power saving / low power mode settings. Normal apps cannot directly toggle Battery Saver through public APIs, so after settings opens the user must enable or disable it manually.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "system_settings_open_date_time_settings",
            method = "device.settings.open_date_time",
            description = "Open the Android Date & time settings page directly. Use this for date, time, automatic time, time zone, or automatic time-zone settings.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "system_settings_open_hotspot_entry",
            method = "device.settings.open_hotspot",
            description = "Open Android hotspot settings. Normal apps cannot reliably toggle hotspot silently through public Android APIs. If the exact hotspot settings page cannot be opened, this returns failure and does not open another settings page.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "system_settings_open_location_entry",
            method = "device.settings.open_location",
            description = "Open Android location settings. If appNameOrPackage is provided, open that app's detail page by package name or installed app label. If it cannot be resolved or opened, return failure and do not open another settings page. If empty, open the system Location settings page.",
            required = emptyList(),
            props = mapOf(
                "appNameOrPackage" to prop("string", "Package name or installed app label. Omit to open the system Location settings page."),
            ),
        ),
        tool(
            name = "system_settings_set_auto_rotate",
            method = "device.settings.set_auto_rotate",
            description = "Enable or disable Android auto rotation. Requires the special modify-system-settings permission.",
            required = listOf("enabled"),
            props = mapOf(
                "enabled" to prop("boolean", "true = auto rotation on, false = off."),
            ),
        ),
        tool(
            name = "system_settings_set_brightness",
            method = "device.settings.set_brightness",
            description = "Set Android screen brightness. Manual mode writes percent from 1 to 100; auto mode only enables automatic brightness and ignores percent. Requires the special modify-system-settings permission.",
            required = listOf("mode"),
            props = mapOf(
                "mode" to propEnum("manual or auto.", listOf("manual", "auto")),
                "percent" to prop("integer", "Brightness percent 1..100 (manual mode only).", default = 50),
            ),
        ),
        tool(
            name = "system_settings_set_eye_comfort",
            method = "device.settings.set_eye_comfort",
            description = "Open Android Display settings for Eye comfort / Night Light / blue light filter / reading mode. Android vendors expose the exact switch differently, so this tool opens Display settings and lets the user finish the switch on that page.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "system_settings_set_font_scale",
            method = "device.settings.set_font_scale",
            description = "Set Android system font scale. Requires the special modify-system-settings permission. Typical values are 0.85 small, 1.0 default, 1.15 large, 1.3 larger, and up to 1.6 extra large.",
            required = listOf("scale"),
            props = mapOf(
                "scale" to prop("number", "Font scale, e.g. 0.85, 1.0, 1.15, 1.3."),
            ),
        ),
        tool(
            name = "system_settings_set_haptic_feedback",
            method = "device.settings.set_haptic",
            description = "Enable or disable Android haptic feedback. Requires the special modify-system-settings permission.",
            required = listOf("enabled"),
            props = mapOf(
                "enabled" to prop("boolean", "true = haptic feedback on, false = off."),
            ),
        ),
        tool(
            name = "system_settings_set_screen_timeout",
            method = "device.settings.set_screen_timeout",
            description = "Set Android screen-off timeout in seconds. Requires the special modify-system-settings permission. Values are clamped to 15..1800 seconds.",
            required = listOf("seconds"),
            props = mapOf(
                "seconds" to prop("integer", "Screen-off timeout in seconds (15..1800)."),
            ),
        ),
        tool(
            name = "system_settings_set_touch_sounds",
            method = "device.settings.set_touch_sounds",
            description = "Enable or disable Android touch sounds. Requires the special modify-system-settings permission.",
            required = listOf("enabled"),
            props = mapOf(
                "enabled" to prop("boolean", "true = touch sounds on, false = off."),
            ),
        ),
        tool(
            name = "system_settings_set_user_rotation",
            method = "device.settings.set_user_rotation",
            description = "Lock Android screen rotation. Requires the special modify-system-settings permission and disables auto rotation. Use portrait, landscape, reverse_portrait, or reverse_landscape.",
            required = listOf("rotation"),
            props = mapOf(
                "rotation" to propEnum("Locked orientation.", listOf("portrait", "landscape", "reverse_portrait", "reverse_landscape")),
            ),
        ),
        tool(
            name = "system_settings_status",
            method = "device.settings.status",
            description = "Return writable system settings permission state plus current screen brightness, font scale, screen timeout, rotation, touch sounds, and haptic feedback. This reads Android system settings only.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "volume_adjust_stream",
            method = "device.volume.adjust",
            description = "Raise or lower one Android audio stream by one system step. Choose this for relative volume changes.",
            required = listOf("stream", "direction"),
            props = mapOf(
                "stream" to propEnum("Which audio stream.", listOf("music", "ring", "alarm", "notification", "call", "system")),
                "direction" to propEnum("up or down.", listOf("up", "down")),
            ),
        ),
        tool(
            name = "volume_set_all_streams_muted",
            method = "device.volume.set_all_muted",
            description = "Mute or unmute all supported Android audio streams and report which streams actually changed. Choose this for whole-device or all-volume mute requests.",
            required = listOf("muted"),
            props = mapOf(
                "muted" to prop("boolean", "true = mute all, false = unmute all."),
            ),
        ),
        tool(
            name = "volume_set_ringer_mode",
            method = "device.volume.set_ringer",
            description = "Set Android phone ringer mode (normal / vibrate / silent). For silent mode, this automatically falls back to muting all audio streams when Android rejects the ringer-mode write.",
            required = listOf("mode"),
            props = mapOf(
                "mode" to propEnum("Ringer mode.", listOf("normal", "vibrate", "silent")),
            ),
        ),
        tool(
            name = "volume_set_stream",
            method = "device.volume.set_stream",
            description = "Set one Android audio stream to a target percentage. Choose this when the user asks for an exact volume level.",
            required = listOf("stream", "percent"),
            props = mapOf(
                "stream" to propEnum("Which audio stream.", listOf("music", "ring", "alarm", "notification", "call", "system")),
                "percent" to prop("integer", "Target volume 0..100."),
            ),
        ),
        tool(
            name = "volume_set_stream_muted",
            method = "device.volume.set_stream_muted",
            description = "Mute or unmute one Android audio stream. This changes a stream mute state, not the phone ringer mode.",
            required = listOf("stream", "muted"),
            props = mapOf(
                "stream" to propEnum("Which audio stream.", listOf("music", "ring", "alarm", "notification", "call", "system")),
                "muted" to prop("boolean", "true = mute, false = unmute."),
            ),
        ),
        tool(
            name = "volume_status",
            method = "device.volume.status",
            description = "Read the current Android volume state for audio streams and the current ringer mode. Read-only.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "wifi_configured_networks",
            method = "device.wifi.configured",
            description = "Return the Android saved Wi-Fi network list. Only SSID, networkId, security type, whether it looks credentialed, whether it is a hidden network, whether it is the current connection, and configuration status are returned; Wi-Fi passwords are never returned. On Android 10+ the saved list is not visible to third-party apps, so only the current connection is reported.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "wifi_connect",
            method = "device.wifi.connect",
            description = "Connect to a Wi-Fi network. The tool first checks Android's saved Wi-Fi configurations for the SSID and connects directly if it exists. If it is not saved, it falls back to Android's Wi-Fi panel when password input is needed (normal apps cannot silently add a new network on Android 10+).",
            required = listOf("ssid"),
            props = mapOf(
                "ssid" to prop("string", "Wi-Fi network name (SSID)."),
                "password" to prop("string", "Passphrase for a network that is not saved yet. Omit for open networks."),
            ),
        ),
        tool(
            name = "wifi_disconnect",
            method = "device.wifi.disconnect",
            description = "Disconnect from the current Wi-Fi access point. The tool first attempts a silent legacy WifiManager disconnect; if Android rejects it, it falls back to opening Android's Wi-Fi panel for user action.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "wifi_forget",
            method = "device.wifi.forget",
            description = "Forget a saved Wi-Fi network. The tool first attempts silent legacy WifiManager removeNetwork, then falls back to Android's Wi-Fi panel for user action.",
            required = listOf("ssid"),
            props = mapOf(
                "ssid" to prop("string", "Wi-Fi network name (SSID) to forget."),
            ),
        ),
        tool(
            name = "wifi_scan_networks",
            method = "device.wifi.scan",
            description = "Scan and return nearby Wi-Fi access points. If Wi-Fi is off, this tool first attempts to enable Wi-Fi directly and only falls back to Android's Wi-Fi panel if direct enable fails. Requires location permissions and device location services. Results can reveal location-sensitive network data.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "wifi_set_enabled",
            method = "device.wifi.set_enabled",
            description = "Enable or disable Android Wi-Fi. The tool first attempts the direct WifiManager operation, then checks whether Android actually reached the requested state; if the request fails or remains pending, it falls back to opening Android's Wi-Fi panel for user action.",
            required = listOf("enabled"),
            props = mapOf(
                "enabled" to prop("boolean", "true = Wi-Fi on, false = off."),
            ),
        ),
        tool(
            name = "wifi_status",
            method = "device.wifi.status",
            description = "Return current Android Wi-Fi status and active Wi-Fi connection details when the app has permission. This reads network state only.",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        // 第 115 批：FoneClaw 画面与 App、位置导航、网页购物（目录 1:1）。
        // get_screen_info / tap_node / input_text / screenshot_take 是
        // Andee 工具的 FoneClaw 名字，method 直接指已有的 screen.*，不另写
        // 执行器；其余十二个是新方法（见 JarvisDispatcher）。
        tool(
            name = "get_screen_info",
            method = "screen.ui_tree",
            description = "FoneClaw 名字：读当前屏幕的元素大纲（与 get_screen_element 同一个工具）。每行一个元素，带节点号（例如 e7），点按/输入都用这个号。不要拿它读通知，用 sysinfo 工具。节点号每次调用都变，只用最新一次返回的。",
            required = emptyList(),
            props = mapOf(
                "verbose" to prop("boolean", "Include extra node detail. Default false.", default = false),
                "with_shot" to prop("boolean", "Include a screenshot alongside the element outline. Default false.", default = false),
            ),
        ),
        tool(
            name = "tap_node",
            method = "screen.tap_id",
            description = "FoneClaw 名字：按节点号点屏幕上的一个元素（与 tap_screen_element 同一个工具）。节点号从最新一次 get_screen_info 的列表里取，形如 e7；列表过期就重读，不要猜号。",
            required = listOf("nodeId"),
            props = mapOf(
                "nodeId" to prop("string", "节点号，形如 \"e7\"，从最新一次 get_screen_info 的列表里取。"),
            ),
        ),
        tool(
            name = "input_text",
            method = "screen.type",
            description = "FoneClaw 名字：往当前应用里一个可见的可编辑框里填文字（与 type_text 同一个工具）。先 get_screen_info 找标了可编辑的节点，把它的节点号传进来；只填字，不提交、不按回车，提交用 submit_input。",
            required = listOf("text"),
            props = mapOf(
                "nodeId" to prop("string", "可编辑框的节点号，形如 \"e7\"。省略时填当前已聚焦的输入框。"),
                "text" to prop("string", "要填的文字（替换原有内容，不是追加）。"),
            ),
        ),
        tool(
            name = "screenshot_take",
            method = "screen.screenshot",
            description = "FoneClaw 名字：截当前屏幕（与 take_screenshot 同一个工具）。截到的图只给大脑自己看，不进相册。只在确实要看图时用：内容本身就是图片（照片/图表/地图）、或 get_screen_info 返回空列表的自绘页面；找控件、读文字用 get_screen_info，别截图。targetType=app 会先打开指定应用再截；notification_shade 只在明确要截通知栏时用，不要拿它读通知内容。",
            required = emptyList(),
            props = mapOf(
                "targetType" to propEnum("截哪里的屏幕。", listOf("current", "app", "notification_shade")),
                "targetApp" to prop("string", "targetType=app 时要打开的应用（包名或显示名）。"),
            ),
        ),
        // 第 118 批：FoneClaw 屏幕补充工具（scroll / screen_ime_enter /
        // screen_run_segment，目录 1:1）。
        tool(
            name = "scroll",
            method = "screen.scroll",
            description = "Scroll the current app: first tries the accessibility scroll action on a scrollable node (the eid node, or the largest scroll container on screen when no eid is given); when the screen exposes no usable scroll container, falls back to a bounded slow swipe. Direction is where the viewport goes: down reveals content below, up above, right to the right, left to the left. distance is how many scrolls (1-10, one is about a page). Returns a summary plus a fresh element list (no screenshot) — use the returned tree for the next action; the tree alone does not prove the content changed.",
            required = listOf("direction"),
            props = mapOf(
                "direction" to propEnum("Where the viewport goes.", listOf("down", "up", "left", "right")),
                "distance" to prop("integer", "How many scrolls (1-10, one is about a page). Default 1.", default = 1),
                "eid" to prop("string", "Node to scroll, from the latest get_screen_info list (e.g. e7). Omit to scroll the largest scroll container on screen."),
            ),
        ),
        tool(
            name = "screen_ime_enter",
            method = "screen.submit_input",
            description = "FoneClaw 名字：触发当前已聚焦的可编辑框的键盘动作（与 submit_input 同一个工具）。按那个框自己声明的动作来：搜索、提交表单或发送消息，具体是哪一个看框的设置；不改文字、不插换行。只在明确要提交时用，不要对没确认的提交重放。Android 11 以上、且编辑器声明了 ACTION_IME_ENTER 才有效。",
            required = emptyList(),
            props = mapOf(
                "id" to prop("string", "要提交的输入框的资源 id。省略时用当前已聚焦的框。"),
            ),
        ),
        tool(
            name = "screen_run_segment",
            method = "screen.run_segment",
            description = "Advance a local GUI goal with several dependent actions using fresh screens. Give the ordered steps and a clear stop condition (stopText or stopNodeId — at least one is required); the segment reads the initial screen itself, runs each step, re-reads after every step, and stops early when the stop condition appears. Prefer ime_enter steps when the focused editor exposes a keyboard action. One step gets at most two retries with fresh observations; exhausted retries end only this segment (the rest is left to atomic screen tools). Returns the performed actions plus the latest screen — completion is only a suggestion, verify from the returned screen. Prefer atomic tools for a single action. This must be the only screen call in this model response.",
            required = listOf("steps"),
            props = mapOf(
                "segmentId" to prop("string", "Label for this run (e.g. open-wechat-moments). Jarvis keeps no stored segment library — steps must be given on every call."),
                "steps" to prop("string", "JSON array of steps, each {action, ...}: tap {eid}, type {text, eid?}, ime_enter {}, wait {ms, max 5000}, swipe {x1,y1,x2,y2 in 0-1000}, scroll {eid?, direction, distance?}. At most 20 steps."),
                "stopText" to prop("string", "Stop when this text appears on screen."),
                "stopNodeId" to prop("string", "Stop when this node (e.g. e12) appears on screen."),
                "maxSteps" to prop("integer", "Max steps to run (1-20). Default 20.", default = 20),
            ),
        ),
        tool(
            name = "camera_take_photo",
            method = "camera.take_photo",
            description = "拍一张新照片：打开系统相机，用户自己按快门，照片存进相册（Pictures/Jarvis），拍好的图会附给模型看。Jarvis 不能悄悄拍照，快门一定是用户按的；镜头 lensFacing 只能尽力请系统相机切（前置/后置），不保证，相机里可能要手动翻一下。不要在 camera_take_photo 后面跟 camera_open_photo，除非用户明确说要看这张照片。",
            required = emptyList(),
            props = mapOf(
                "lensFacing" to propEnum("镜头。默认 auto（相机自己的默认镜头）。", listOf("auto", "front", "back")),
                "explicitLensSelection" to prop("boolean", "只有用户明确说了前置/自拍/后置时才 true；平时拍一张保持 false。", default = false),
            ),
        ),
        tool(
            name = "camera_open_photo",
            method = "camera.open_photo",
            description = "在相册里打开一张照片看。indexFromLatest 从 1 开始按最新往前数：1 是最新一张，2 是第二新，以此类推。只在用户明确说要看某张照片时用。",
            required = emptyList(),
            props = mapOf(
                "indexFromLatest" to prop("integer", "从最新往前数的第几张，1=最新。默认 1。", default = 1),
            ),
        ),
        tool(
            name = "screenshot_open",
            method = "camera.open_screenshot",
            description = "在相册里打开一张已存的截图看。index 从 1 开始，sortOrder=newest 时 1 是最新一张截图，oldest 时 1 是最旧一张。只在用户明确说要看某张截图时用；要截当前屏幕用 screenshot_take。",
            required = emptyList(),
            props = mapOf(
                "index" to prop("integer", "第几张，1 开始。默认 1。", default = 1),
                "sortOrder" to propEnum("排序。", listOf("newest", "oldest")),
            ),
        ),
        tool(
            name = "cross_app_read_screen",
            method = "screen.cross_app_read",
            description = "打开一个应用并读它当前屏幕的元素大纲（打开+读屏一步做，不要拆成 launch_app 再 get_screen_info）。只在一次请求里既要打开某应用又要读/找/点里面的控件时用；只打开不读屏用 launch_app。返回的是打开后的元素大纲，节点号用法与 get_screen_info 相同。",
            required = emptyList(),
            props = mapOf(
                "packageName" to prop("string", "应用包名（例如 com.tencent.mm），有包名优先用包名。"),
                "appName" to prop("string", "应用显示名（例如“微信”），没包名时用。"),
            ),
        ),
        tool(
            name = "play_store_check_app",
            method = "app.play_store_check",
            description = "查一个确切的包名在 Google Play 上有没有上架（只读的联网检查）。用之前先确认包名是对的，不要猜。国内的手机一般打不开 Play，查不到先说网络问题，不要编。",
            required = listOf("packageName"),
            props = mapOf(
                "packageName" to prop("string", "确切的 Android 包名，例如 com.example.app。"),
            ),
        ),
        tool(
            name = "play_store_install",
            method = "app.play_store_install",
            description = "打开 Google Play 里指定包名的应用详情页，点安装，等装完。只在包名确切时用；包名不知道先问用户要，不要拿搜索结果猜。注意：这台魅族手机很可能根本没装 Google Play 商店，没装时工具会如实说装不了；只打开了商店页不等于装好了，没等到装完也会如实说。",
            required = listOf("packageName"),
            props = mapOf(
                "packageName" to prop("string", "确切的 Android 包名。"),
            ),
        ),
        tool(
            name = "get_installed_map_apps",
            method = "device.map_apps",
            description = "查这台手机上装了哪些地图应用（显示名 + 包名），给导航类工具选地图用。只读。",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "location_search_nearby_place",
            method = "map.nearby_search",
            description = "按当前位置搜附近的地点（例如“肯德基”“加油站”“停车场”），返回候选地点和距离。只在用户明确说要找、核实、选一个地点或导航目的地不明确时用；建日程时用户给的地名直接当 location 用，不要为此调这个工具。返回的是真实查到的地点，不编地址和坐标。",
            required = listOf("query"),
            props = mapOf(
                "query" to prop("string", "要找的地点名。"),
                "radiusMeters" to prop("integer", "搜多远，米。默认 5000。", default = 5000),
            ),
        ),
        tool(
            name = "map_navigate",
            method = "map.navigate",
            description = "在地图应用里打开去目的地的路线/导航页。优先用高德地图（这台手机上装着）；没装高德时用系统地图（geo:）打开。只按给的参数开路线，不读设备数据。目的地给名字就行，工具自己解析坐标；解析不出来时会在地图里搜名字，点结果再导航。只打开了导航页不等于到了，绝不要说“已到达”。",
            required = emptyList(),
            props = mapOf(
                "destination" to prop("string", "目的地名字（例如“新乡站”）。有经纬度时也可只给经纬度。"),
                "mode" to propEnum("出行方式。", listOf("driving", "transit", "walking", "cycling")),
                "latitude" to prop("number", "目的地纬度（有就给，没有就只给名字）。"),
                "longitude" to prop("number", "目的地经度。"),
            ),
        ),
        tool(
            name = "web_search",
            method = "web.search",
            description = "上网搜相关网页，返回标题、网址和摘要。先走 Bing（国内能打开），不行再走 DuckDuckGo；两个都没返回就如实说搜不到，不要编结果、编网址。",
            required = listOf("query"),
            props = mapOf(
                "query" to prop("string", "搜索词。"),
            ),
        ),
        tool(
            name = "web_fetch",
            method = "web.fetch",
            description = "按网址抓一个网页，返回可读正文（最多 maxChars 字）。只用用户给的或搜索结果里的确切网址，不要换 host、改路径、改参数。这是只读抓取，不是交互式浏览器，JS 渲染的页面可能只能读到空壳，读不到就如实说。",
            required = listOf("url"),
            props = mapOf(
                "url" to prop("string", "完整网址，http(s) 开头。"),
                "maxChars" to prop("integer", "最多返回多少字正文。默认 8000，上限 20000。", default = 8000),
            ),
        ),
        tool(
            name = "shopping_compare",
            method = "web.shopping_compare",
            description = "给商品比价：上网搜淘宝、京东、拼多多等平台的公开报价，返回比价线索。返回的是搜索快照里的报价，不是实时结算价、库存或优惠价，买之前到商品页再核对。绝不编价格、编商品、编链接。",
            required = listOf("product"),
            props = mapOf(
                "product" to prop("string", "商品名，例如“Pixel 9 手机壳”。"),
            ),
        ),
        // 第 116 批：FoneClaw 任务/工作流/快捷方式/技能/插件（目录 1:1）。
        // 技能工具名用目录 v0.4.0 的名字（add_skill / enable_skill …），
        // 不是 v0.1.x 的 skill_add…；定时任务（scheduled_task_* 六个）不在
        // 这批：它们要一个无人值守跑自动化的引擎，Jarvis 没有，另算一批。
        tool(
            name = "task_create",
            method = "task.create",
            description = "给这次请求建一个内部执行计划：一次把步骤全列进来，后来再调是追加、不清旧项。步骤标题用 items（JSON 数组字符串，如 [\"查天气\",\"订票\"]，单个标题也行）。注意：这只是大脑自己的执行清单，不是用户的常驻待办——用户要留的待办、备忘走 memo_create。",
            required = listOf("items"),
            props = mapOf(
                "items" to prop("string", "执行步骤标题：JSON 数组字符串，如 [\"查天气\",\"订票\"]；单个标题字符串也行。"),
            ),
        ),
        tool(
            name = "task_list",
            method = "task.list",
            description = "列这次请求的执行计划项。不传 status 时只列待开始 / 进行中 / 卡住了的；传 all 列全部；传某一档只列那一档。",
            required = emptyList(),
            props = mapOf(
                "status" to propEnum("只列哪一档：open、in_progress、blocked、done、abandoned 或 all。默认不传时只列 open / in_progress / blocked。", listOf("open", "in_progress", "blocked", "done", "abandoned", "all")),
                "limit" to prop("integer", "最多返回几项。默认 20。", default = 20),
            ),
        ),
        tool(
            name = "task_update",
            method = "task.update",
            description = "改一项执行计划的状态。done 与 abandoned 是终态，改不动；重复当前状态不做事；标成进行中时其它进行中的项会退回待开始（一次只做一项）。",
            required = listOf("taskId", "status"),
            props = mapOf(
                "taskId" to prop("string", "计划项 id，task_list 结果里的 [#数字]（只传数字）。"),
                "status" to propEnum("改成哪一档。", listOf("open", "in_progress", "blocked", "done", "abandoned")),
            ),
        ),
        tool(
            name = "workflow_save",
            method = "workflow.save",
            description = "存一个可复用的工作流：只保存，不执行、不排期。stepsJson 必须是 JSON 数组字符串，每步 {toolName, arguments}；目前只支持 mail_list / mail_read / mail_send / mail_delete / mail_account_list 五个工具（目录原话），别的工具名存不进去。id 不给就从名字转。",
            required = listOf("name", "stepsJson"),
            props = mapOf(
                "id" to prop("string", "工作流 id，小写字母/数字/连字符。不给就从名字转。"),
                "name" to prop("string", "工作流名字。"),
                "description" to prop("string", "一句话说明这个工作流是干什么的。"),
                "matchPhrases" to prop("string", "触发句，逗号分隔；也可以传 JSON 数组。"),
                "stepsJson" to prop("string", "步骤的 JSON 数组字符串，每步 {toolName, arguments}。"),
            ),
        ),
        tool(
            name = "workflow_list",
            method = "workflow.list",
            description = "列已保存的工作流（名字、描述、步数、触发句）。",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "workflow_delete",
            method = "workflow.delete",
            description = "按 id 删一个已保存的工作流；已跑过的动作不会撤销。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "工作流 id，workflow_list 结果里的。"),
            ),
        ),
        tool(
            name = "shortcut_save_agent_prompt",
            method = "shortcut.save_agent_prompt",
            description = "存一个快捷方式：点一下就把 prompt 里那句话发给大脑。只保存、不执行；只有用户确认了标题、描述和行为之后再调。同名会覆盖旧的。",
            required = listOf("title", "prompt"),
            props = mapOf(
                "title" to prop("string", "快捷方式名字。"),
                "description" to prop("string", "一句话说明这个快捷方式是干什么的。"),
                "prompt" to prop("string", "点一下要发给大脑的那句话。"),
            ),
        ),
        tool(
            name = "shortcut_save_direct_tool",
            method = "shortcut.save_direct_tool",
            description = "存一个直接跑工具步骤的快捷方式：每一步都要能完整对应到已知工具、参数齐全。只保存、不执行；同名会覆盖旧的。",
            required = listOf("title", "stepsJson"),
            props = mapOf(
                "title" to prop("string", "快捷方式名字。"),
                "description" to prop("string", "一句话说明这个快捷方式是干什么的。"),
                "stepsJson" to prop("string", "步骤的 JSON 数组字符串，每步 {toolName, arguments}，toolName 必须是 ToolSchemas 里有的工具名。"),
            ),
        ),
        // 第 118 批：FoneClaw 行程计划工具（travel_plan_* 四个，目录 1:1）。
        // 只存行程，不建日历、不建待办、不订票、不订房。行程内容由大脑按用户
        // 给的事实编，工具只校验形状；缺了必填的行程事实（目的地、出发地、
        // 出发时间）就拒绝，不编默认值。改行程要传当前修订号，对不上就报冲突。
        tool(
            name = "travel_plan_create",
            method = "travel_plan.create",
            description = "Save a complete new travel plan (data only — no calendar entries, no bookings). Destination, departure place, departure time, per-day itinerary, preparation checklist and packing list are all required; the tool checks their shape but never invents trip facts. A retry with the same id and identical content returns the existing plan; the same id with different content is refused.",
            required = listOf("destination", "departure", "departureTime", "days", "preparation", "packing"),
            props = mapOf(
                "id" to prop("string", "Plan id, lowercase letters/digits/hyphens (e.g. beijing-2026-12-20). Omit to derive one from destination + first date."),
                "destination" to prop("string", "Destination, or the city route in order."),
                "departure" to prop("string", "Departure place."),
                "departureTime" to prop("string", "Departure time, HH:mm (e.g. 08:30)."),
                "cityLegs" to prop("string", "JSON array of city legs, each {city, arrive?, depart?}. Omit for a single-city trip."),
                "days" to prop("string", "JSON array of days, each {date: yyyy-MM-dd, stops: [{start: HH:mm, minutes: 1-1440, title, kind?, note?}]}. Dates in order, at least one stop per day."),
                "preparation" to prop("string", "JSON array of strings: pre-trip preparation checklist (non-empty)."),
                "packing" to prop("string", "Packing list as a JSON object (by category) or array (non-empty)."),
                "budget" to prop("string", "Budget, e.g. 5000. Omit when unknown."),
                "currency" to prop("string", "Budget currency, e.g. CNY. Default CNY.", default = "CNY"),
                "travelers" to prop("integer", "Number of travelers. Default 1.", default = 1),
                "pace" to prop("string", "Pace, e.g. relaxed / moderate / tight."),
                "places" to prop("string", "Places to visit, as text."),
                "zoneId" to prop("string", "Timezone id, e.g. Asia/Shanghai."),
                "other" to prop("string", "Anything else about the trip."),
            ),
        ),
        tool(
            name = "travel_plan_read",
            method = "travel_plan.read",
            description = "Read a saved travel plan in full. Read before updating — the update needs the current revision number.",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "Plan id, from travel_plan_create."),
            ),
        ),
        tool(
            name = "travel_plan_update",
            method = "travel_plan.update",
            description = "Update a saved travel plan. Only the fields given change; the rest stay. revision must match the current one — a mismatch reports a conflict and changes nothing (read again, then merge). mode=EDIT changes parts of the plan, REPLAN reworks the whole trip. Changing days archives the old version.",
            required = listOf("id", "revision"),
            props = mapOf(
                "id" to prop("string", "Plan id."),
                "revision" to prop("integer", "Current revision number from travel_plan_read."),
                "mode" to propEnum("EDIT = change parts, REPLAN = rework the whole trip. Default EDIT.", listOf("EDIT", "REPLAN")),
                "destination" to prop("string", "New destination (omit to keep)."),
                "departure" to prop("string", "New departure place (omit to keep)."),
                "departureTime" to prop("string", "New departure time, HH:mm (omit to keep)."),
                "cityLegs" to prop("string", "New city legs as a JSON array (omit to keep)."),
                "days" to prop("string", "New days as a JSON array (omit to keep). Dates in order, at least one stop per day."),
                "preparation" to prop("string", "New preparation checklist as a JSON array (omit to keep)."),
                "packing" to prop("string", "New packing list as a JSON object or array (omit to keep)."),
                "budget" to prop("string", "New budget (omit to keep)."),
                "currency" to prop("string", "New budget currency (omit to keep)."),
                "travelers" to prop("integer", "New traveler count (omit or 0 to keep)."),
                "pace" to prop("string", "New pace (omit to keep)."),
                "places" to prop("string", "New places text (omit to keep)."),
                "zoneId" to prop("string", "New timezone id (omit to keep)."),
                "other" to prop("string", "New other-notes text (omit to keep)."),
            ),
        ),
        tool(
            name = "travel_plan_append_days",
            method = "travel_plan.append_days",
            description = "Add days to the end of a saved travel plan. The new days must start the day after the plan's last day and run consecutively. revision must match the current one — a mismatch reports a conflict and changes nothing. The old version is archived.",
            required = listOf("id", "revision", "newDays"),
            props = mapOf(
                "id" to prop("string", "Plan id."),
                "revision" to prop("integer", "Current revision number from travel_plan_read."),
                "newDays" to prop("string", "JSON array of days to append, each {date: yyyy-MM-dd, stops: [{start: HH:mm, minutes: 1-1440, title, kind?, note?}]}, starting the day after the last existing day."),
            ),
        ),
        tool(
            name = "add_skill",
            method = "skill.add",
            description = "加一个新技能（SKILL.md 知识包）：content 是整篇 SKILL.md（开头 ---...--- 的 front matter 里 description 必填）。校验通过才写，默认已启用；已存在同名技能时不覆盖，改内容用 update_skill。id 不给就从正文 name 转。",
            required = listOf("content"),
            props = mapOf(
                "id" to prop("string", "技能 id，小写字母/数字/连字符。不给就从正文 name 转。"),
                "content" to prop("string", "整篇 SKILL.md 文本。"),
            ),
        ),
        tool(
            name = "enable_skill",
            method = "skill.enable",
            description = "启用一个用户技能，让大脑能看到它、用它。只放行校验通过的；草稿启用后就不再是草稿。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "技能 id，list_skills 结果里的。"),
                "name" to prop("string", "技能 id 的别名，没传 id 时用它。"),
            ),
        ),
        tool(
            name = "disable_skill",
            method = "skill.disable",
            description = "停用一个用户技能，大脑看不到它了，文件还在。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "技能 id，list_skills 结果里的。"),
                "name" to prop("string", "技能 id 的别名，没传 id 时用它。"),
            ),
        ),
        tool(
            name = "remove_skill",
            method = "skill.remove",
            description = "删除一个技能，整个目录（含存档）一起删。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "技能 id，list_skills 结果里的。"),
                "name" to prop("string", "技能 id 的别名，没传 id 时用它。"),
            ),
        ),
        tool(
            name = "update_skill",
            method = "skill.update",
            description = "改一个已有的技能：旧版先存档，再写新版；启用/草稿状态不动。content 是整篇 SKILL.md，校验通过才写。",
            required = listOf("id", "content"),
            props = mapOf(
                "id" to prop("string", "技能 id，list_skills 结果里的。"),
                "content" to prop("string", "整篇 SKILL.md 文本。"),
            ),
        ),
        tool(
            name = "rollback_skill",
            method = "skill.rollback",
            description = "把一个技能恢复到最近一次存档的版本；恢复前把当前版也存档，还能再滚回去。没改过就没存档，恢复不了。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "技能 id，list_skills 结果里的。"),
                "name" to prop("string", "技能 id 的别名，没传 id 时用它。"),
            ),
        ),
        tool(
            name = "list_skills",
            method = "skill.list",
            description = "列用户技能和系统技能：来源、启用状态、校验状态。系统技能目前是空的（APK 里没内置）；用户技能同名会覆盖系统技能。",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "load_skill_detail",
            method = "skill.load",
            description = "读一个技能的全文，注入到当前对话里当做法。只返回 SKILL.md 本身，同一目录下的脚本/资源不加载；技能名必须用 list_skills 里的准确 id。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "技能 id，list_skills 结果里的。"),
                "name" to prop("string", "技能 id 的别名，没传 id 时用它。"),
            ),
        ),
        tool(
            name = "save_skill_draft",
            method = "skill.save_draft",
            description = "把一篇 SKILL.md 存为停用的用户技能草稿（大脑看不到）；校验一样做。已存在同名技能时不覆盖。",
            required = listOf("content"),
            props = mapOf(
                "id" to prop("string", "技能 id，小写字母/数字/连字符。不给就从正文 name 转。"),
                "content" to prop("string", "整篇 SKILL.md 文本。"),
            ),
        ),
        tool(
            name = "preview_skill_import",
            method = "skill.preview_import",
            description = "预览一篇粘贴来的 SKILL.md：只解析、校验，不保存。返回技能 id、描述、版本、引用工具、校验结果和当前状态。",
            required = listOf("content"),
            props = mapOf(
                "content" to prop("string", "整篇 SKILL.md 文本。"),
            ),
        ),
        tool(
            name = "accept_skill_proposal",
            method = "skill.proposals_accept",
            description = "接受一条待确认的技能提案：内容当技能导入（已存在就按更新走，先存档），提案从箱子里拿掉。接受前要用户确认过。",
            required = listOf("proposalId"),
            props = mapOf(
                "proposalId" to prop("string", "提案 id，list_skill_proposals 结果里的。"),
            ),
        ),
        tool(
            name = "reject_skill_proposal",
            method = "skill.proposals_reject",
            description = "拒绝一条待确认的技能提案，从箱子里拿掉，不留档。",
            required = listOf("proposalId"),
            props = mapOf(
                "proposalId" to prop("string", "提案 id，list_skill_proposals 结果里的。"),
            ),
        ),
        tool(
            name = "list_skill_proposals",
            method = "skill.proposals_list",
            description = "列待确认的技能提案（目前是空的：还没有新建提案的工具）。",
            required = emptyList(),
            props = emptyMap<String, JSONObject>(),
        ),
        tool(
            name = "plugin_search",
            method = "plugin.search",
            description = "搜官方 FoneClaw 插件的元数据（名字、显示名、包名、能力）。query 为空列全部；只搜元数据，不下载、不安装。在线索引够不到时会用 2026-12-02 的内置快照并明说。",
            required = emptyList(),
            props = mapOf(
                "query" to prop("string", "搜什么能力或插件名；空着列全部。"),
            ),
        ),
        tool(
            name = "plugin_request_install",
            method = "plugin.request_install",
            description = "给一个官方插件立安装提案并存下来：只立提案，不下载、不安装——Jarvis 现在没有插件安装系统，提案先存着，等用户确认、等装插件的功能有了再走下一步。pluginName 可以是插件名、包名或显示名。",
            required = listOf("pluginName"),
            props = mapOf(
                "pluginName" to prop("string", "插件名（如 foneclaw:file-manager）、包名或显示名。"),
            ),
        ),
        // 第 117 批：FoneClaw 系统信息（目录 1:1）。只读本地缓存（通知监听器
        // 随到随存 + 短信/通话/日程近 7 天的采集），从不扫 live 系统源、不开
        // 系统面板。邮件没进缓存（走 live mail_list），无障碍输入没采。
        tool(
            name = "sysinfo_query",
            method = "sysinfo.query",
            description = "查本地已采集的系统信息会话（通知 / 短信 / 通话 / 日程），按来源、时间窗或关键词。只读缓存：缓存超过 6 小时没同步时先采一轮再查；采集可能不全、记录可能不是最新，查到的行带 threadKey，可与 live 工具的结果去重。返回会话摘要，不贴全文；全文用 sysinfo_thread 读。",
            required = emptyList(),
            props = mapOf(
                "sourceType" to propEnum("只查哪路：all、notification、sms、call、calendar。默认 all。", listOf("all", "notification", "sms", "call", "calendar")),
                "keyword" to prop("string", "关键词（标题/摘要/正文里含它才算）。"),
                "startLocalDateTime" to prop("string", "时间窗开始，yyyy-MM-dd HH:mm 本机时区；不传不限。"),
                "endLocalDateTime" to prop("string", "时间窗结束，yyyy-MM-dd HH:mm 本机时区；不传不限。"),
                "limit" to prop("integer", "最多返回几个会话。默认 20。", default = 20),
            ),
        ),
        tool(
            name = "sysinfo_thread",
            method = "sysinfo.thread",
            description = "读一个系统信息会话的全部事件（全文），最新在前。threadKey 是 sysinfo_query 结果里的 [方括号]。",
            required = listOf("threadKey"),
            props = mapOf(
                "threadKey" to prop("string", "会话键，如 notification:com.tencent.mm、sms:12、call:13812345678、calendar:42。"),
                "limit" to prop("integer", "最多返回几条事件。默认 50。", default = 50),
            ),
        ),
        tool(
            name = "sysinfo_mark_reviewed",
            method = "sysinfo.mark_reviewed",
            description = "把系统信息事件标为已读。eventIds 是事件 id 列表（JSON 数组或逗号分隔），threadKey 是整会话标已读；二选一，至少给一个。",
            required = emptyList(),
            props = mapOf(
                "eventIds" to prop("array", "事件 id 列表，如 [1, 2, 3]。"),
                "threadKey" to prop("string", "会话键，整会话标已读。"),
            ),
        ),
        tool(
            name = "sysinfo_delete",
            method = "sysinfo.delete",
            description = "删本地系统信息缓存。至少给一个过滤（threadKey / sourceType / keyword / beforeLocalDateTime），多个过滤是 AND；或传 deleteAll=true 删全表。只删缓存，原始通知、短信、通话记录、日历一个都不动。",
            required = emptyList(),
            props = mapOf(
                "threadKey" to prop("string", "只删这个会话。"),
                "sourceType" to propEnum("只删这一路。", listOf("notification", "sms", "call", "calendar")),
                "keyword" to prop("string", "只删标题/摘要/正文里含这个词的。"),
                "beforeLocalDateTime" to prop("string", "只删这个时间之前的，yyyy-MM-dd HH:mm 本机时区。"),
                "deleteAll" to prop("boolean", "true = 删全表（不要任何过滤）。默认 false。"),
            ),
        ),
        // 第 119 批：FoneClaw 定时任务（scheduled_task_* 六个，目录 1:1）。
        // 无人值守执行只做只读的事：读本地数据（晨报组稿 + 系统信息缓存）、
        // 只读网上查资料、模型出摘要，结果发系统通知；不碰屏幕、不发消息、
        // 不改本机状态（执行器不走大脑/分发器，ASK 工具不在执行路径上）。
        // once 是创建后下一次到点，不是任意未来日期；Android 可能晚几分钟。
        tool(
            name = "scheduled_task_create",
            method = "scheduled_task.create",
            description = "建一个本地定时任务：到点自动跑，结果发系统通知。executionType 是 news_brief（新闻简报：本地晨报 + 网上查新闻 + 摘要）或 prompt（通用指令：按指令查资料 + 摘要回答）。repeat 是 once（创建后下一次到点跑一次）、daily、weekdays（周一至周五）或 weekly（要给 daysOfWeek）。researchMode 只对 news_brief 有效：quick_summary 最多一次搜索、不抓网页，standard 允许一次搜索 + 最多抓两个网页；换指令不带 researchMode 会清掉旧的预设。无人值守时只做只读查资料，不点屏幕、不发消息；prompt 里嵌的日期改不了排期。",
            required = listOf("title", "hour", "minute"),
            props = mapOf(
                "title" to prop("string", "任务名，如“每天早报”。"),
                "prompt" to prop("string", "到点要执行的指令；news_brief 不写默认查今日新闻，prompt 任务必须写。"),
                "hour" to prop("integer", "到点的小时，0–23，本机时区。"),
                "minute" to prop("integer", "到点的分钟，0–59，本机时区。"),
                "repeat" to propEnum("重复规则：once / daily / weekdays / weekly。默认 daily。", listOf("once", "daily", "weekdays", "weekly")),
                "daysOfWeek" to prop("array", "weekly 时星期几跑，JSON 数组，如 [2,3,4,5,6]（1=周日，7=周六）。"),
                "executionType" to propEnum("执行类型：news_brief 新闻简报 / prompt 通用指令。默认 news_brief。", listOf("news_brief", "prompt")),
                "researchMode" to propEnum("只对 news_brief 有效：quick_summary / standard。默认 standard。", listOf("quick_summary", "standard")),
            ),
        ),
        tool(
            name = "scheduled_task_update",
            method = "scheduled_task.update",
            description = "改一个已存定时任务的指令和/或 researchMode。标题、排期与开关原样保留；换指令不带 researchMode 会清掉旧的预设研究模式。只改 mode 时 prompt 不传。researchMode 只对 news_brief 任务有效。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "任务 id，scheduled_task_list 里看。"),
                "prompt" to prop("string", "新的指令。"),
                "researchMode" to propEnum("新的研究模式：quick_summary / standard。", listOf("quick_summary", "standard")),
            ),
        ),
        tool(
            name = "scheduled_task_delete",
            method = "scheduled_task.delete",
            description = "永久删一个本地定时任务，并取消它的触发器。以前的运行历史还留着。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "任务 id，scheduled_task_list 里看。"),
            ),
        ),
        tool(
            name = "scheduled_task_list",
            method = "scheduled_task.list",
            description = "列本地定时任务：每个任务的 id、标题、到点时间、重复规则、开关状态、执行类型、研究模式、下次时间与上次运行结果。只读。",
            required = emptyList(),
            props = mapOf(),
        ),
        tool(
            name = "scheduled_task_run_now",
            method = "scheduled_task.run_now",
            description = "马上手动跑一次已存的定时任务：只确认入队（约 2 秒后开始），不是跑完了；跑完会发通知。同一任务已有轮次在跑/在排队时，这次请求会被合并，不重跑。手动跑跟定时跑走同一条执行路径（只读查资料 + 摘要）。",
            required = listOf("id"),
            props = mapOf(
                "id" to prop("string", "任务 id，scheduled_task_list 里看。"),
            ),
        ),
        tool(
            name = "scheduled_task_set_enabled",
            method = "scheduled_task.set_enabled",
            description = "启用或停用一个本地定时任务。停用只取消未来触发，任务本身与运行历史都留着；启用会重新布防到下一次到点。",
            required = listOf("id", "enabled"),
            props = mapOf(
                "id" to prop("string", "任务 id，scheduled_task_list 里看。"),
                "enabled" to prop("boolean", "true = 启用，false = 停用。"),
            ),
        ),
    )

    /** Lookup: given a tool name, return the method string the dispatcher routes on. */
    fun methodOf(toolName: String): String? =
        TOOLS.firstOrNull { it.getString("name") == toolName }?.optString("method")?.ifEmpty { null }

    // ---- builders ----

    /**
     * @param localOnly true for the brain's private notebook tools: kept in
     *   [all] (the on-device brain sees them) but stripped by [forHub]. Set
     *   explicitly on each of the five rather than inferred from the `note.`
     *   prefix — a tool silently escaping to the hub is not something that
     *   should happen because someone renamed something.
     */
    private fun tool(
        name: String, method: String, description: String,
        required: List<String>, props: Map<String, JSONObject>,
        localOnly: Boolean = false,
    ): JSONObject {
        val propsObj = JSONObject()
        for ((k, v) in props) propsObj.put(k, v)
        val reqArr = JSONArray()
        for (r in required) reqArr.put(r)
        val o = JSONObject()
            .put("name", name)
            .put("method", method)
            .put("description", description)
            .put(
                "parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", propsObj)
                    .put("required", reqArr)
            )
        if (localOnly) o.put("localOnly", true)
        return o
    }

    private fun prop(type: String, description: String, default: Any? = null): JSONObject {
        val o = JSONObject().put("type", type).put("description", description)
        if (default != null) o.put("default", default)
        return o
    }

    private fun propEnum(description: String, values: List<String>): JSONObject {
        val arr = JSONArray()
        for (v in values) arr.put(v)
        return JSONObject()
            .put("type", "string")
            .put("description", description)
            .put("enum", arr)
    }
}
