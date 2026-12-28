# Product

## Register

product

## Users

People who already pay for Real-Debrid and want to watch what they have there, on their phone. They know what a torrent is, but when they open Debbie they usually want to watch something, not manage transfers.

## Product Purpose

Debbie is a media center for Real-Debrid on Android. It shows the user's own library as films and series, remembers where they stopped, and plays video in the app or on a Chromecast. New titles come in through search, magnet links, or `.torrent` files. Managing torrents stays possible, in its own tab.

Authentication is OAuth device flow or a pasted API token. Posters and descriptions come from TMDB, with a key each user enters themselves. Tokens and keys live in encrypted on-device storage and nowhere else.

## Brand Personality

Calm, direct, fast. Debbie states facts in short plain sentences. The artwork carries the color; the interface around it stays quiet.

## Anti-references

- **Torrent-site UI.** No clutter, no ad-shaped buttons, no dense tables.
- **Other streaming brands.** Familiar patterns are welcome (poster rows, continue watching), copied logos, names, and brand colors are not.
- **SaaS dashboards.** No stat blocks or charts on the home screen.

## Design Principles

- **Watching comes first.** From opening the app to a playing video takes one tap for something already started, two for anything else in the library.
- **Works without posters.** No TMDB key, no match, or no connection still gives a usable library with titles.
- **State facts.** Copy reports what is true (status, size, time left). It never persuades.
- **Details have a place.** Hashes, hosts, and status codes belong in Torrents, not on Home.
- **Privacy is structural.** Tokens and keys stay encrypted on the device.

## Accessibility & Inclusion

Target WCAG 2.1 AA. Never rely on color alone: pair status hues with a text label. Every poster has its title as text. Keep tap targets at 48dp or more. Motion is limited to functional state changes.
