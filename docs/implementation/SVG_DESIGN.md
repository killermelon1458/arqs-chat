# SVG pictures

An SVG file in a chat is shown like a photo: a preview, and the viewer, where enlarging stays sharp. The file is sent, counted and saved as an ordinary file and is never changed. Switch: `-Psvg` (`BuildConfig.SVG`). Without it, and whenever a drawing cannot be shown, it is an ordinary file.

## Library

`com.caverock:androidsvg-aar:1.4` (AndroidSVG), pinned in `app/build.gradle.kts` and the lock files. SHA-256 of the AAR: `02a5b08a2b35d2d58eb2eaca9d84ac00fb341da725fdbd653ea3ed130437e95a`.

- Apache License 2.0, 200 KB, no dependencies. Plain Java on Android's `Canvas`: no browser, no scripts, no native code of its own, no network code.
- Maintenance is slow: 1.4 is of May 2019. The repository is not archived; its last change was in June 2025.
- Known vulnerability: CVE-2017-1000498 (external entities), fixed in 1.3. Circular references and very expensive drawings are not handled by the library, so they are handled here.

## Safety

| Danger | What stops it |
|---|---|
| A fault in the library or in Android's drawing code, or running out of memory | `SvgService` draws in an isolated process. Android gives it no permission, no network and none of the app's files; it gets the bytes through a pipe and returns a bitmap. The app survives its end and shows an ordinary file. |
| A drawing that never ends (references to references) | The process ends itself after 5 seconds; the app waits 12 at most. After one enlarged part that fails, the viewer asks for no more. |
| The same harm again each time the chat opens | The app does not try a refused file again at the same size until it is restarted, and after every failure the next drawing gets a new process. Good drawings share one until it was idle for 20 seconds. A file that took the process over could therefore falsify drawings shown shortly after it, but has no network to send anything out. Drawings have a queue of their own, so photos never wait for one. |
| Entities, external references | Any `<!ENTITY`, stylesheet instruction, `@import`, `href` that is not `#…` or `data:`, and `url()` that is not, refuses the whole file, as does an element inside `<style>`. Entities are off in the library too, and it has no file resolver. |
| Size | 4 MB, 50,000 elements, 100 levels, 25 million pixels in embedded pictures, 160 MB of layers for see-through groups, 4096 pixels a side, sides up to 40:1. |
| A wrong name or type | Only the content decides: the first element has to be `svg`. |

Text uses Android's own fonts. Compressed drawings (`.svgz`) and files in UTF-16 stay ordinary files. Animations show their first state. Filters (blur, shadows) are not drawn; that is a limit of the library.

## Drawing

`decodeImage` recognises a drawing and asks for it with the longer side at 1024 (chat) or 2048 pixels (viewer), on a light ground (`#F2F2F2`) in both themes. When the viewer is enlarged and the fingers rest, it asks for just the visible part at the size of the screen and lays it over the picture.

Tests: `SvgDrawingTest` (drawing and limits), `SvgScreensTest` (chat, viewer), `SvgDeviceTest` (the isolated process on a phone; needs a build with `-Psvg`).
