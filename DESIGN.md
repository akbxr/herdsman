# Herdsman: design

**Subject.** The agents (tego, Claude Code, omp…) running in Herdr on akbar's
Mac, seen from an Android phone. **Audience:** one developer away from his
desk. **The app's one job:** show which agents need you and let you answer
them in a few taps.

## Direction: ear tags

Herdr is a herder. The things it herds already carry numbers: every terminal
has an address (`t12`, `t14`), the way livestock carry ear tags. Each agent is
drawn as a plastic ear tag (domed top, punched hole, a stamped number), and
the tag's color is its state. You read the herd from across the room:
a yellow tag needs you.

First idea was the usual agent dashboard: cards with a status pill and a
dot. That works for any monitoring app, so it says nothing about Herdr.
The tags keep the same information but come from the subject.

Since the redesign the tags are small and grey, with the program's initial and
a dot for its state. Only a tag that needs you is yellow all over. Eleven big
coloured tags at once said nothing; one yellow one among grey ones does.

## Tokens

A near-black, almost neutral ground. The state colors are Tokyo Night's, as on
akbar's Mac, and they are the only color on a screen. The terminal keeps its
own Storm background (`#24283b`): it is the Mac's.

| Name | Hex | Use |
|---|---|---|
| Night | `#0e0f13` | screen background |
| Well | `#15161b` | sunk: code, folded tool runs, a picture's ground |
| Pen | `#1b1d23` | raised: your messages, the message box, pills, sheets |
| Rule | `#2c2f38` | hairlines, the selected tab |
| Ink | `#e6e8ee` | text, and the one main action on a screen |
| Dust | `#8f94a3` | secondary text, idle |
| Tag yellow | `#e0af68` | needs you (blocked): the one loud color |
| Working blue | `#7aa2f7` | working |
| Done mint | `#9ece6a` | finished turn, unseen: ready to review |

Type:
- **The phone's own sans**: everything you read. It has every weight, and is
  what the phone draws best.
- **Martian Mono**: only what is stamped on a tag.
- **JetBrains Mono**: the terminal, code, commands.

Icons are one family of 1.8-weight lines (Icons.kt), after Lucide.

## Layout

```
Herd                          Agent (tap a row)
┌─────────────────────────┐   ┌─────────────────────────┐
│ AKBARs-MacBook   (≡ ☰ ♪)│   │ ‹ T  Fix the nav bar ⌕ ⋮│
│ 1 needs you · 2 working │   │      Working · tego · t3│
│                         │   │ ( Chat | Changes | Term )│
│ ! Needs you           ⌄ │   │         (your message)  │
│ T  Fix the nav bar    ⋮ │   │ › Ran 6 commands        │
│    tego · Tab 1         │   │ [▦][▦][▦▶]              │
│ ✓ Ready to review     ⌄ │   │ The answer, plain text  │
│ O  api refactor       ⋮ │   │                         │
│ ◑ Working             ⌄ │   │ ╭─────────────────────╮ │
│                         │   │ │ Message, @files…    │ │
│ (⌕ ▭ …)             (+) │   │ │ +  Opus · high ⌄  ↑ │ │
└─────────────────────────┘   └─────────────────────────┘
```

The herd is shelves by state, what needs you first; a shelf folds. By machine
and window is a choice away. The bar floats at the thumb: search, the Mac's
window, more, and the one filled button, New.

In the chat, only you have a bubble. Answers are the page. Tool runs say what
they did in words and fold to one line; a failed call shows its result without
asking. Nothing sits over the message box but the agent's work: quick replies
were there, and only took room.

## Pictures and videos

Work is often looked at, not read: renders, screenshots, sheets of frames.
What a tool looked at is a row of small ones under its calls. What an answer
names is large, over its file's name. The Mac sends each one's size with the
chat, so nothing moves when it loads. The viewer goes through all of the
conversation's, and a short video plays again from its start.

A paused video is a picture to judge: nothing lies over it, and the keys under
it go frame by frame. Marks are red, yellow or cyan with a dark edge, so they
show on any picture. A marked picture goes to the message box, never by itself
to the agent.

The notification of a finished agent shows its result, whole: Android cuts off
what is too high, so a tall picture gets clear room at its sides. It comes
without a second sound, and only from the turn that just ended. No picture is
better than an old one.

## The terminal

An agent opens on its chat, a shell on its terminal. That is the terminal
itself: the same bytes the Mac's Herdr gets, drawn by xterm.js in the Mac's
colors, and the phone's keyboard typing into it. Around it, only what a phone
keyboard lacks (Esc, Tab, sticky Ctrl, arrows, Enter, Paste) and one plain line
saying whose size it has, because the program reflows when the phone takes over
and that should never be a surprise.

Nothing of it is cut off: a pane wider than the phone shrinks until all its
columns show, too small to read long but enough to see what goes on. Full
screen turns it sideways, alone, at a size to read.

## Signature

The ear tags, and one motion tied to them: a tag that turns yellow swings
once on its hole, the way a tag moves when the animal turns its head. Else
only what is still going moves: a working agent's dot, a light over what
runs. These share one slow beat (Beat.kt): a short move in a few pictures,
then a rest, never an endless animation, which draws the whole screen on
every frame. With animations turned off in Android settings nothing swings
or moves; in battery saver the dots and lights stand still.

## Copy

Sentence case, plain verbs. States: "Needs you", "Working", "Done", "Idle".
Buttons say what happens: "Connect", "Send", "Show on Mac".
Errors say what to do: "Can't reach your Mac. Check that herdsman is
running and Tailscale is on."
