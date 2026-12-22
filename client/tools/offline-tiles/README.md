# Offline map tiles for the phone map

`fetch_tiles.py` downloads OpenTopoMap (base) and OpenSnowMap (piste overlay) tiles for
the Chongli ski area into MBTiles files that the phone map reads when there is no signal.
Python 3 standard library only.

## Download

```
python3 client/tools/offline-tiles/fetch_tiles.py --layer topo --out topo.mbtiles
python3 client/tools/offline-tiles/fetch_tiles.py --layer snow --out snow.mbtiles
```

Check the size first, without downloading anything:

```
python3 client/tools/offline-tiles/fetch_tiles.py --layer topo --dry-run
```

Coverage: the overview box at z10-15, plus each resort box at z16 (see `areas.json`).
The boxes are estimates. Before leaving, check them against openstreetmap.org and edit
`areas.json` if a resort is cut off. Use `--areas FILE` for another area file.

Options: `--rate` (requests per second, default 2.0), `--user-agent` (default
`RustPTT-offline-tiles/1.0`, contains no personal information).

The download is resumable: run the same command again and tiles already in the file are
skipped. Empty areas of the snow layer (HTTP 404) are not stored. Other errors are
retried 3 times with backoff; if some tiles still fail the script exits with 1, so rerun it.

## Push to the phone

The app reads `getExternalFilesDir(null)/tiles/topo.mbtiles` and `snow.mbtiles`. Create the
folder first (it may not exist yet), then push:

```
adb shell mkdir -p /sdcard/Android/data/se.lublin.mumla/files/tiles
adb push topo.mbtiles /sdcard/Android/data/se.lublin.mumla/files/tiles/topo.mbtiles
adb push snow.mbtiles /sdcard/Android/data/se.lublin.mumla/files/tiles/snow.mbtiles
```

`tile_row` is stored in TMS order (`2^z - 1 - y`), as MBTiles requires, and the `tiles`
table uses INTEGER columns because the phone's reader queries with text values.

## Licence and usage policy

Tiles are (c) OpenStreetMap contributors; OpenTopoMap and OpenSnowMap are CC-BY-SA. The
app shows this attribution on the map. Both are volunteer-run servers: keep the default
rate (or lower), do not run several downloads in parallel, and fetch only the area you need.

## Tests

```
python3 -m unittest discover -s client/tools/offline-tiles
```

The tests are offline (fake fetch and sleep).
