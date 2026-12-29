# Telegram Android UI source

Upstream: https://github.com/TelegramMessenger/Telegram-Android

Revision: `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`

Additional local implementations based on behavior at the revision above:

- `ui/Cells/ChatMessageCell.java` (freezeCell and setMessageObject) informed grouped update deferral in `ChatTransitionUpdates.kt`, `NativeChatThreadView.kt` and `MessageAdapter.kt`.
- `messenger/ImageLoader.java` informed keyed priority dispatch in `MediaDecodeQueue.kt`. The fairness limit and local file decoding are project-specific.

The following file is copied unchanged from upstream:

- `TMessagesProj/src/main/java/org/telegram/ui/Components/MessageBackgroundDrawable.java`
  → `modules/chat-thread/android/src/main/java/org/telegram/ui/Components/MessageBackgroundDrawable.java`
  SHA-256: `956b8330fc5743a77fd5f62fcee0448639f8cc83750f8e4e5aa752fa872ca419`.

- `TMessagesProj/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java`
  → `modules/chat-thread/android/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java`

SHA-256: `747f7b8f511249f14bc1b567088d7e0da3639729263a6f56243eb61c2ba19387`.

Upstream license: GNU GPL version 2, included in [COPYING](COPYING).
Check individual file notices and third-party licenses as additional files are
imported. The upstream repository also contains components with their own
licenses. Review the licensing of the combined application before distribution.

The message-entry curve in `MessageAdapter.kt` now uses this class with the
control points from upstream `ChatListItemAnimator`.

Adaptations in this project

- `TelegramBubblePath.java` contains the full-cell path generation from
  `MessageDrawable.generatePath`, with a local bounds and density wrapper.
- `LocalImageRequestGuard.java` adapts the key and generation checks from
  `ImageReceiver.setImageBitmapByKey` to local asynchronous bitmap requests.
- `MessageAdapter.kt` uses the path for text and media clipping, the background
  drawable for message highlighting, and the request guard for decoded frames.

The upstream classes `ActionBarLayout`, `ChatActivity`, `ChatMessageCell`,
`ChatListItemAnimator` and `ImageReceiver` have additional Telegram-specific
dependencies. They have not been copied in full.

Local companion implementations

- Components/ChatAttachAlertGallery.kt uses the Android MediaStore.
- Components/PhotoViewerVideo.kt controls AndroidX Media3 playback.
- Cells/ChatMediaLayout.kt computes dimensions from local attachment metadata.
These files implement local behavior alongside the adaptations below.

Additional adaptations

- `Components/ChatAttachAlert.kt` adapts the attachment presentation and
  dismissal lifecycle for a single Activity window.
- `PhotoViewer.kt` adapts zoom target clamping and return geometry to local
  ImageView and Media3 surfaces.
- `ChatActivityUpdates.kt` adapts deferred chat updates to local snapshots,
  keyboard transitions and AndroidX RecyclerView layout.

- Local Kotlin adaptations in `ActionBar/ActionBarLayout.kt` and
  `ActionBar/ActionBarStack.kt` use Telegram Android ActionBarLayout's
  touch dispatch, page presentation and back preview model with Activity-owned
  views and AndroidX back callbacks.

- `ChatActivityViewport.kt` adapts ChatActivity opening positions and scrolling
  to a forward AndroidX RecyclerView with locally committed message IDs.
- `Components/ChatActivityEnterView.kt` adapts the editor and send transition
  from ChatActivityEnterView, including the local asynchronous reply lifecycle.

- `AlbumMosaic.kt` adapts aspect-ratio cropping and candidate-row scoring
  from Telegram Android's `MessageObject.GroupedMessages.calculate`.
  Local layouts adapt the two-, three- and four-item branches, including
  spanning tiles, and score row partitions for larger sets and panoramas.
  Widths, spacing and minimum heights use local constraints.

- `StaticLayoutEx.java` is adapted from the upstream file of the same name.
  System resource density and Android logging replace Telegram utilities.
  The Telegram-specific animated emoji span check is omitted.
- `org/telegram/messenger/ImageReceiver.kt` adapts ImageReceiver's keyed image
  and thumbnail lifecycle, memory-hit and crossfade decisions for local frames.
- `org/telegram/ui/Cells/ChatMessageCell.kt` adapts the measurement, background
  bounds, drawing state and time transitions of ChatMessageCell. Local text
  and media subclasses provide content, interactions and attachment data.
- `TelegramMessageBatchMotion.kt` and `TelegramPageMotion.kt` adapt the
  list-add and ActionBarLayout animation timing to the local page and list owners.
- Message text and media captions now use the adapted StaticLayoutEx.

The complete Telegram activity, message cell, navigation host, list animator
and image receiver are not included. Their application-specific dependencies
remain implemented by the local app.
- `NativePhotoView.kt` adapts PhotoViewer's centered zoom, bounded pan,
  double-tap scale and 250 ms deceleration to the local image viewer.

- `TelegramTextMessageHandoff.kt` adapts the separate source/destination text
  layouts, geometric interpolation and crossfade from TextMessageEnterTransition.
  Replies and link cards reuse the local cell renderer. Changed line offsets
  and wrapping use separate source and destination layouts.
- `TextEnterGeometry.java` adapts the upper and lower edge interpolation
  from TextMessageEnterTransition.onDraw. Horizontal motion retains its
  independent easing curve.
- Message cells use Android URL spans for web and email links, with local hit
  testing and explicit user-initiated intents.

- `TelegramBackSlide.kt`, `NativeChatPageLayout.kt` and `PageVisibility.kt`
  adapt the prepare, track, cancel and complete flow of ActionBarLayout
  (prepareForMoving, onTouchEvent, animateBackEndAnimation and onSlideAnimationEnd).
  Local Activity hosts, AndroidX predictive back and short travel are retained.

- `DialogRow.kt` and `NativeConversationListView.kt` adapt the update-mask
  decisions from `ui/Cells/DialogCell.java` to RecyclerView payloads. The
  SQLite snapshot, thumbnail ownership and discovery remain independent
  of Telegram's controllers.
- `CanvasDialogCell.kt` and `DialogCellGeometry.kt` adapt the measurement,
  cached text layout and drawing approach from DialogCell.onMeasure,
  buildLayout and onDraw. The local cell uses a separate Android action
  button and local typography, sizing and accessibility policies.

Runtime excerpts from the pinned Telegram Android revision, trimmed for the
local AndroidX list, message model and window host:

- ui/Cells/DialogCell.java (onDraw, buildLayout and measurement) → DialogCellMetrics.java
- ui/DialogsActivity.java (setDialogsListFrozen) → DialogsListFreeze.java
- ui/Cells/ChatMessageCell.java (calcBackgroundWidth) → ChatMessageCellLayout.java
- ui/recyclerview/ChatListItemAnimator.java (runMessageEnterTransition and animateAddImpl) → ChatListItemAnimator.java
- ui/TextMessageEnterTransition.java (onDraw, bottom gradient and crossfade) → TextMessageEnterTransition.java and TextEnterGeometry.java
- ui/Components/ChatActivityEnterView.java (sendMessageInternal and startMessageTransition) → ChatActivityEnterTransition.java
- messenger/ImageReceiver.java (drawDrawable aspect-fit and center-crop branches) → ImageReceiverRegion.java
- ui/ActionBar/ActionBarLayout.java (startLayoutAnimation frame timing) → ActionBarLayoutClock.java

The upstream snapshots under upstream/ are reference sources, outside the
Android source set. The runtime files above are modified excerpts, not full
copies of the corresponding upstream classes.
