# Photos, raw photos and very large pictures

Ordinary photos show by themselves. Work that takes long or much storage happens only when somebody asks for it. No part of the app holds a whole photo file, or a whole unpacked photo, in memory where that can be avoided.

## What shows by itself

`PhotoFile` reads the header first and then decides. It needs at most a few seconds, once, on the slowest phone tried.

| Kind | Shown by itself up to |
|---|---|
| JPEG | 210 megapixels and 100 MB |
| JPEG, progressive | the same, if unpacking it takes at most 320 MB |
| HEIC | 210 megapixels and 100 MB, from Android 9, and above 24 megapixels only with enough free memory on the phone (four bytes for each pixel and 400 MB) |
| PNG, WebP, GIF | 100 megapixels and 100 MB; interlaced PNG 80 MB unpacked |
| DNG | the picture that the camera stored inside, up to 32 MB |

Anything else is a file with its name and size. A baseline JPEG above these limits gets **View picture**. Very large PNG, WebP, HEIC and progressive JPEG stay files, because no part of them can be read without unpacking what is before it.

The preview (1024 pixels) of a photo from 4 megapixels or 2 MB on is kept in `files/kept/<file>/preview`, written after it is shown. A photo above 30 megapixels that ended the app twice while it was read is not tried again. Enlarged, the viewer reads the part on the screen from the file.

## Cleaning and sending

`PhotoCleaner` works on a `PhotoSource` and gives a list of pieces of the original, so that a file of any size is sent without being held. The compressed picture data is not touched.

**DNG** (`RawPhotos`): the GPS block, and locations in EXIF, XMP and the stored preview, are overwritten in place. Length, places and raw data stay as they are. The camera's own private notes stay too, as their form is not published. If a location is certain or possible and cannot be removed, the user chooses between sending with it and not sending; neither is preselected. The same question comes for TIFF and other raw formats. A file chosen as a *file* goes unchanged, as before.

## Very large pictures

Switch: `-PlargePictures`. Without it they are ordinary files.

`LargeJpeg` (module `files`, no Android) follows the packed data of a baseline JPEG once:

- For every 512 pixels of every row of units it notes the place in the file and the values that the next block builds on. With these 14 bytes a tile can be cut out of the original later **without loss**: its bits are copied, only the first value of each row is written anew.
- From the lowest values of each block it makes the picture at a quarter of the size in the same pass.
- If the file has restart marks at the start of its rows, parts are followed side by side on up to four cores.

`LargePicture` keeps one file per picture, `files/kept/<file>/large`: the index, the copy at a quarter of the size and smaller ones as JPEG tiles, and a table of them. Full and half size always come from the original. That is why this takes a few percent of the original's size.

It is written as `large.part` and renamed when it is complete. Unfinished ones are deleted at the next start and after a failure or Cancel. All of them together take at most 1 GB; the ones not looked at for longest go first. 200 MB of storage stay free.

`LargePictures` prepares one picture after the other for the whole process, `PictureService` keeps the app running for it. The notifications name neither the picture nor a person. `ChatEngine.kept` belongs to the message's file: it goes when the file goes, and a sweep removes what no file refers to.

## Hostile files

Nothing is read on the thread that draws. Of metadata the first orientation counts, and only the beginning of it is read. Headers of a very large JPEG end at 32 MB, with at most 4 MB of colour profiles and 100 tables. A TIFF has at most 200 directories with 10,000 entries together, and of a raw photo at most 16 stored pictures are tried, each by its first MB.

Sizes are checked before anything is unpacked. Everything that is read from a file is checked against its length; whatever does not fit ends in `Refused` and leaves an ordinary file. The time is bounded by the length of the file, as data that ends early ends the work. Preparing needs memory for one row of tiles per core, whatever the height.

## Tests

`PhotoCleanerTest`, `RawPhotosTest`, `LargeJpegTest` (tiles are compared pixel by pixel with the whole picture; damaged files), `PhotoFileTest`, `LargePicturesTest` (asking, canceling, failing, ending in the middle, storage), and on phones `PhotoDeviceTest`, `ManyPhotosDeviceTest` and `LargePictureDeviceTest`, which take their pictures from the cache folder `lab`.
