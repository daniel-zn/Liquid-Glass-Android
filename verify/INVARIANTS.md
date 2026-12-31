# What this library relies on, and how we know

`verify/run.sh` checks everything below without a device, in about two minutes.

How an invariant is known:

- **proved**: Z3 finds no counterexample for any input (`proofs/lemmas.py`), or every case there is was tried
  (`proofs/exhaustive.cpp`, `view_tree.py`, `paths.cpp`). A bound such as "5 views" is part of the statement.
- **tested**: random cases against a statement about the real code. Not a proof.
- **refuted**: it did not hold. The counterexample is given, and what was done.

Tests that draw use Robolectric's native graphics: the real framework and HWUI of API 35, rasterised by the CPU.
There is no GPU, video decoder, second process or vendor driver in them. `L` is `LogicPropertiesTest`,
`G` `GlassPropertiesTest`, `R` `RecordingPropertiesTest`, `V` `ViewTreePropertiesTest`, `B` `BackdropPropertiesTest`,
`W` `WidgetPropertiesTest`, `K` `native/kernel_properties.cpp`.

## Recordings of the backdrop

A recording on a hardware canvas doesn't hold pixels. It refers to the render nodes of the views it shows, and HWUI
follows these references in every frame.

| Invariant | How it is known |
|---|---|
| No reference leads back to where it came from; HWUI would follow it until its stack overflows and the process is gone | proved for every tree of up to 6 views (173,007,582 cases; `run.sh` does up to 5), every choice of glass, source and undrawn views, and any history: `view_tree.py`. The real code: tested, V `noChangeOfTheTree…`. **Refuted** in five places before, see below |
| In no frame is a node reached that the window didn't bring up to date | the same proof. Each of its seven rules is needed: without it there is a counterexample of at most 3 views |
| What counts as outside of its parent is exactly what the framework doesn't draw | tested pixel by pixel, V `whatIsLeftOut…`. **Refuted** twice: a view that only touches the edge is drawn, an empty one isn't |
| A frame goes at most `most²` = 16,384 ways to the same glass, and at most `most` = 128 when nothing changes | proved for every history of 5 panes with `most` up to 3: `paths.cpp`; in general by the argument below. The real code: tested, V `aFrameNeverGoes…`, `newGlassIsCounted…`, `whatMovesFarBehind…`. **Refuted** twice: with 24 overlapping panes there were 2²³; and a window could come to rest before glass in front had counted again |
| What is shown is what a complete redraw would show | tested, V `whatIsShown…`. **Refuted** in eleven ways, see below |
| Without a change nothing is recorded, and no frame is drawn | tested, G `recordsOnlyWhen…`, R `glassFollowsEveryChange…`, V `recordingsEnd…`. **Refuted**: with `enableDynamicBackground` 60 frames of 60 were drawn at rest, on every path |
| Glass that other glass shows is a layer, so its effect runs once a frame; glass that nothing shows is none, as that takes memory | tested, R `glassIsALayer…`. Views with a translation count as being everywhere, as they do when the framework draws. **Refuted** before: the effect ran again for every pane in front that cut the glass off elsewhere |
| Glass without effect is invisible, however its containers are scrolled and moved | tested, R `glassWithoutEffectIsInvisible` |
| A copy looks as the framework would have drawn it | tested, R `aCopyLooksLikeTheOriginal` |

**Ways and work.** HWUI renders glass into a layer once a frame, however much other glass shows it, but walks to it
once for every way that leads there, which took 0.4 µs each here. So the ways only matter when they explode, and
`most` is chosen so that they don't: 128 leaves eight panes that all lie over each other exactly as they are.

**Why `most²`.** A pane's recording is a tree of at most `most` ways when it is made, because what lies behind the
pane is drawn before it and is final. In a later frame some of the recordings in that tree are made again. The topmost
of these replace at most `most` nodes, each by a tree of at most `most` ways. This needs counts that are true when a
recording is made: with counts noted earlier, each pair of a pane that is recorded again and one that isn't multiplies
the ways once more (`paths.cpp` shows 22 for `most` = 4). Two kinds of glass show more than one recording: a
`ScrollEdgeBlurView` two, a control on a glass panel also that of the panel. For them the limits add up.

**Coming to rest.** Glass counts before a frame, but how much lies behind it is only final once all of that is drawn. So
a recording that changes a count asks for one more frame, in which the glass in front of it counts again. This ends,
since a count that stays the same asks for nothing (V `recordingsEnd…`; `paths.cpp` needs at most 3 frames for 5 panes).
The same goes for glass that comes back into its container. Glass in front of it that is asked first counts it one frame
late, and `most²` doesn't bound that single frame.

## Pixels on the CPU (`glass.cpp`)

| Invariant | How it is known |
|---|---|
| The weights of every blur kernel sum to exactly 65536, fall outwards and fit 16 bits | proved, all 127,680,513 widths |
| A blurred pixel lies between the darkest and the brightest under the kernel, and no sum leaves 32 bits | proved. K also checks: white stays white (**refuted** before: 255 became 183, 163 or 154) |
| Averaging, interpolation and bilinear sampling fit 16 bits and stay between their samples | proved |
| Every byte survives the way to linear light and back | proved, all 256 |
| No displaced sample lies outside of the picture | proved for every size up to 2²⁰ |
| Blurring in place never overwrites a row that is still to be read | proved for every height and radius |
| Nothing outside of the image is read or written | tested, K with address and undefined behaviour sanitizers, on x86; without them also as ARM code |
| Channels stay premultiplied; the blur is close to a float gaussian; mirrored pictures give mirrored results | tested, K |

## Geometry, clocks and threads

| Invariant | How it is known |
|---|---|
| A square bevel bent by at most half its width never shows the picture mirrored | proved. For the bevels that fall off faster: tested, L `withinTheCap…` |
| … and more than that doesn't either | **refuted**: bevel 10, refraction 6 mirrors. That is why there is a cap (`refractionNoFold`), and why it is a choice |
| Glass over a live video is never brighter than its opacity (premultiplied) | proved, for every picture, veil, frost and rim light |
| It is never darker than a plain picture behind it | proved up to 96 % white, and tested, B `liveGlassIsOnePiece…`. **Refuted** before: the rim light turned 245 of 255 into 241. Still refuted beyond 96 %, which is the light the picture is lifted to: 250 becomes 248 at a veil of 0.4 |
| Its lip bends less the deeper it is and ends without a step | proved; tested, B `theLipOfLiveGlass…` |
| Its lip never shows the picture mirrored | **refuted**: a round edge always does, in a line (5.7 px of a 40 px bevel at a refraction of 24). The look wants it |
| The range a shader may sample is ordered and inside the recording | proved. **Refuted** before for content of a few pixels: `clamp(x, 5, 3)` is undefined |
| The recorded margin is enough for the blur or an outward lip, and at most 8 px more than that | proved; tested, L `theRecordingReaches…`. **Refuted** before: at least 32 px, up to twice what was needed. For both at once it isn't exact: blurred pixels at the end of an outward lip repeat the edge of the recording |
| A blur at a reduced scale is the same blur | proved that it is wide enough there to hide the pixels; tested, L `aBlurAtAReducedScale…` |
| The clock of a looping video measures the short way round, and counting loops changes nothing | proved. **Refuted** before: a position past the end started a new seek every time |
| `31 a + b` notices every new picture in one of two backdrops | proved as long as versions only rise; **refuted** if one may fall (0, 31 and 1, 0). They don't, and `BackdropUnderlay.underlayVersion` says so now |
| A failed copy is retried less and less often, at least every 2 s | proved. **Refuted** before: with `fps = 0` it was tried again at once, for ever |
| A picture is never written while it is shown or waits to be shown | tested in every order of up to 12 steps of the two threads, L `aPictureIsNeverWritten…` |
| No float property keeps a value that isn't a number | tested on every property of every widget, W. **Refuted**: `pressScale = NaN` made the view vanish; `coerceIn` lets NaN through |

## Counterexamples found here

Each is a test now, named after what should hold.

| What went wrong | Test |
|---|---|
| Glass behind another one brought to the front, then pressed: circle, crash | V `noChangeOfTheTree…` |
| A view outside of its parent isn't drawn, but glass recorded it. When a view moved from there onto that glass: circle, crash | V `whatTheWindowDoesNotDraw…` |
| A pane moved out of its container was no longer followed, though the container's display list still referred to it: circle, crash. The proof had assumed that such a list holds just what is drawn | V `glassMovedOut…` |
| Something far from a control on a glass panel came to the front; the panel's shared backdrop kept the old order: circle, crash | V `aControlNotices…` |
| A drawable whose source is its own host, or lies inside it: "Recording currently in progress", crash | V `glassMayNameItsOwnView…` |
| Overlapping panes: 24 of them took 3.2 s a frame | R `aFrameIsAffordable…` |
| Twelve blurred panes over each other: every blur ran again for each pane in front of it | R `glassIsALayer…` |
| Glass came behind a pane that was to be redrawn anyway: glass in front of that one was still drawn for the old count when the window came to rest, or stayed out though there was room | V `whatMovesFarBehind…` |
| A panel came to rest with a translation: its controls showed the panel's material as far off as the panel had moved | R `controlsOfASlidingPanel…` |
| Glass that lies outside of its parent, where the window doesn't draw it, was counted; glass that came back from there wasn't | V `whatMovesFarBehind…`, `aFrameNeverGoes…` with the seeds from 60109 on |
| Every recording of a `ScrollEdgeBlurView` made all other glass count again, and asked for one more frame, though nothing had changed | R `glassRecordedAgain…` |
| Hidden views were counted as shown; one that moved onto a pane made that pane's count go round in circles | V `whatIsHidden…` |
| Panes added one by one inside of recorded containers: the same | R `glassThatComesLater…` |
| Rows scrolled under a bar stayed invisible in it | R `glassShowsWhatEntersItsArea` |
| Glass that was hidden for one frame, or in a selector's other state, came back empty: HWUI empties such nodes | R `glassLooksTheSame…` |
| Glass over a source that draws itself (an image, a list's dividers) kept its first picture | R `glassFollowsASource…` |
| `LiquidGlassView` showed views that were gone, hidden or moved until something redrew it | V `whatIsShown…` |
| Glass scrolled out of sight asked for another frame in every frame | G `glassOutOfSight…` |
| A moving average never reached its target, and every step redrew the glass | L `aSteadyBackdropSettles` |
| The GPU aberration was black where it sampled outside | G `theFallbacksAgree` |
| The CPU path kept the old picture after a change of brightness: it compared 8 × 8 samples | G `theClassicPipeline…` |
| The video behind a `LiquidGlassView` stood still, as the view never told its backdrop that it is there | B `anUnderlayKnows…` |
| A refresh during a copy was lost, for good with `fps = 0`; a copy that ended after `release()` brought its picture back | B `aCopierUnderAnyUse…` |
| A window that was closed and shown again was no longer followed | B `aWindowThatWasClosed…` |
| Panes sharing pixels drew them twice | B `thePictureViewDraws…` |
| Right-to-left: every tap chose the first tab | W `aTapSelects…` |
| The tab indicator stayed stretched, or on the wrong tab after one was removed | W `afterAnyUse…` |

## Bugs fixed in the history

| Commit | Test |
|---|---|
| 3476336 caches that never hit, or hit wrongly; scrolled sources shifted | G `followsWhatIsBehind…`, G `theClassicPipeline…`, R `glassWithoutEffect…` |
| 137a813 aberration along the diagonal | G `theFallbacksAgree`, K |
| e228efe, 44ad72c, 1ec5648, 901baba lost or needless work after a move | G `movingToAnotherParent…`, `movingTheBounds…`, `recordsOnlyWhen…`, `aMovingPanel…` |
| 49ebca8 (#12), 308eb76, 5a0d03c, a6abdc8, aa7d46a glass in glass | G `anyTreeOfGlass…`, `showsTheSamePictureHoweverDeep…`, `followsWhatIsBehind…` |
| af32ed2 glass inside of a container drawable; c6f2d18 fading glass | G `showsTheSamePictureInside…`, `alphaBlends…` |
| 3de3a8b (#13), 0e6a327 highlight | G `theRimIsLit…`, `theHighlightTurns…` |
| 50b683d, fa20d3c, cae5180, c4fdc94, c73715b shape of the lens | L `withinTheCap…`, `theLensFits…`, `theConvexLip…`, `theCropHolds…` |
| 4d62cb1, 33a051b, 768160b, 4ed1b11 look of live glass | B `liveGlassIsOnePiece…`, `theLipOfLiveGlass…`, L `theLensFits…` |
| ad9bcd7, 9ff38ea, 7d3a131 video decoder late or silent | L `theLoopClock…`, `aSlowDecoder…`, `aSilentDecoder…` |
| d50d556, f9573f1, c88c4f8, 86bc998, 00e59ea overlay and window copies | L `aLayerIsDrawn…`, B `theLayersPanes…`, `aWindowIsCopied…` |
| f15903b, f859ee4, 3024a97, 5c8fb69, 11a385e (#9), 3e9b38b (#17) widgets | W `aPressScales…`, `theDialogIsNarrow…`, `everyPublicWidget…`, `theToast…` |
| a8ff465 demo overlay below the status bar | `DemoPropertiesTest` |
| 4f917af, 07f4922, 42e6bd7, 2d6f78c, 2caa072, a380d7a, ed8e871 build, docs, texts, 16 KB pages | `config.py` |
| The docs named the upstream project to depend on, whose package is another one: none of their examples compiled | `config.py` |

Without a test, as they need a device: handing the EGL context and the decoder over to a new clip (7d3a131; its timing
is tested) and that a `WebView` below glass needs a hardware layer (16afe4d, documentation).

## Known not to hold

- **What is redrawn alone isn't always the same as a whole new picture.** In one of 600 random view trees (seed 7251
  of an earlier search) 49 pixels at a refracted edge differed, one of them by 3 of 255, the others by less. The cause
  is not known.
- Glass that was moved out of its container isn't counted as a way, though a frame goes there until the container is
  drawn again.
- Containers that clip or skip children in drawing code of their own aren't recognised: their children count as drawn.
- Two windows with glass over each other's content aren't kept from forming a circle.
- A source in another window that draws itself is followed when that window draws, not before.
- One view with two glass drawables that share a `BackdropUnderlay` is forgotten by it when the first one leaves.
- `LiveRim` and `GlassRimOverlay` don't apply `tint` and `glassTint`; `GlassLook` doesn't check its values.
- Glass shows its still lens until the first picture of a video, and that isn't the same: a convex lip samples outward
  there, the veil is grey, the rim light narrower, and there is no `frost`.
- The bevel of a convex lip isn't continuous in the size: at twice as long as wide its limit jumps from 34 % to 46 %
  of the short side, which shows if a control is animated across that shape.
- Views are told apart by `identityHashCode`: two with the same one, swapped in place, would go unnoticed.
