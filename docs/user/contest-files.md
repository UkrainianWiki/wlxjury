<a id="o-contest-files"></a>
# The contest's files

This page covers the contest's files page and, for admins, importing the files, the upload
period and the local image cache.

**Contest files** shows all the files of the contest in a gallery, with the region menu of a
monuments contest, and a large view of each file. It is in the pages menu at the start of the top
bar, on **Statistics** (where you start) and on a gallery; on a page without filters, the top
bar has a link to it instead.

The page has three tabs, each with its number of files after its name (the **Conflicts of
interest** count shows only to those who may see authors):

- **All files**;
- **Deleted on Commons**: the files that were deleted on Commons;
- **Conflicts of interest**: the contest's files that are conflicts of interest, each with the
  person whose file it is (see [What a conflict of interest is](conflicts.md#o-conflicts)).
  Above them are the people whose files they are, each with their role and number of files.

The files are in rows of whole photos, as in a round's gallery; a photo opens the file's large view, also with
the keyboard (Tab to it, then Enter). A file deleted on Commons has a red frame and, on its photo's lower edge, two
links that open in a new tab: **Deleted on Commons** with the date it was found deleted, to the file's page on
Commons, where its deletion log says why, and **Request undeletion**, to Commons' page where anyone can ask for a
file to be undeleted. Its photo is the copy the tool kept; with none kept, a grey box. On the **Conflicts of
interest** tab, under each photo is whose file it is and their role, which screen readers also say.
**Back to gallery** (or Esc) in a file's large view brings you back to its page, at the file, marked
**Last viewed**, as in a round's gallery (see [Opening a file in the large
view](juror-large-view.md#j-open-large-view)).

Before the pager is the **Loading files** menu, as on a round's gallery: **Pages** (the default) or **Continuous**,
which loads the next files as you scroll down, about a screen at a time, with the same **Next files** button, line
under the files and **Continue with the next files** after a few hundred files (see [Pages or continuous
loading](juror-gallery.md#j-tile-loading)). With **Continuous**, the address follows the files you scroll past, and
the browser's Back from a file's large view opens the list at that file, marked **Last viewed**. Files imported
while you scroll may be shown twice or not at all until you reload: the list goes on by the files' places.

The **Import and cache** button next to the contest's name is only for admins, who import the
files with it (see [Importing the contest's files](#a-import-files)).

<img src="images/organizer-contest-files.png" alt="The contest's files as an organizer sees them: the region menu and the pager in the top bar, the Authors button, the three tabs with their counts and the first row of photos, and no import button" width="1280">

Jurors can't open this page: it is for the contest's admins and organizers. A juror who follows
an old link to it gets the "no access" page, which suggests their round's gallery. Jurors reach a
monument's files in their own round instead (see [A monument's
page](monuments-authors.md#o-monuments)).

<a id="a-import-files"></a>
## Importing the contest's files

> **For admins and root.**

Admins bring files into the contest with **Import and cache** on the [contest files
page](#o-contest-files). Root can also use the contest's **Files source** link (**Set the
source** if it has none) on the contests page. The page's **Files source** takes a Commons
category or a page, or a pasted list of files in **Or file list**, and **Import files** adds
them. Imports only add: no file is removed, and all the contest's rounds choose from these files.
An import runs in the background, with its progress above the form. While an import of the
contest is queued or running, **Import files** and **Update monuments** are disabled, with the
reason beside them, and work again when it has finished, failed or been cancelled. When it has
finished, the page loads again to show what the import added, so anything typed in the form
meanwhile is lost; after a failed or cancelled import the form stays as typed.

<img src="images/admin-import-files.png" alt="The import: Commons category or page with files, with the contest's category, Or file list, the number of files, Import files and Update monuments" width="1280">

<a id="a-import-name"></a>
### A source name without `Category:`

A source that starts with `Category:` or `Template:` (or another namespace, such as `Commons:`)
is read as it is, and so is a pasted list. A name without any such prefix, for example `Images
from Wiki Loves Monuments 2026 in Nepal`, is checked on Commons first, for **Import files** and
**Update monuments** alike, before anything starts:

- if Commons has only a page of that name, or only the category `Category:<name>`, the import
  uses that one (a category is saved as the contest's source with its `Category:` prefix);
- if it has both, the page asks which one you mean and shows each one's file count, with a link
  to look at it on Commons. The tool preselects the category, usually the one you mean. Check
  that the names and counts are what you expected: a page of the same name may exist by chance,
  or the name may have been copied from the wrong place. Change the choice if needed and press
  the button again;
- if it has neither, nothing starts, and the page says so: check the name, or add `Category:` in
  front of a category's name;
- if Commons can't be reached to check it (within 5 seconds), nothing starts and the page
  says so, keeping the name: the import needs Commons anyway. Try again later, or add
  `Category:` in front of a category's name yourself.

<a id="a-import-nothing"></a>
### An import that found nothing

When a finished import added no file (its source gave none, or only files that are missing on
Commons or in none of the contest's country categories), the page says so under the import, so
that you can check the name. When an import from a page skipped files that are in none of this
contest's country categories, the page says how many: the page probably belongs to another
contest or year.

<a id="a-update-monuments"></a>
### Updating monuments and the image cache

For monuments contests **Update monuments** refreshes the files' monument ids. For Ukrainian
contests it also reads the monument lists on Wikipedia: each monument's name, place, Commons
category and Wikidata item, which the [monument's page](monuments-authors.md#o-monuments) shows.
Monuments read before the Wikidata items were stored get theirs the next time it runs. It runs in
the background, with its progress. **Update monuments** is also disabled while the monument lists
are being updated, for this contest or for another year's contest that uses the same lists. This
page can't follow another contest's update: reload the page to see when it is over.

**Download images locally**, further down the page, fills the tool's [local image
cache](#a-image-cache).

<a id="a-contest-health"></a>
## The contest health report

> **For admins and root.**

**Contest health**, under the contest's name, opens a read-only report on the contest: its files
and import sources, and checks of its rounds (for example empty, frozen or being created, and
which are open to jurors). Only the contest's admins and root see the link and the page.

<a id="a-upload-period"></a>
## The upload period

> **For admins and root.** The section **Upload period** is on the page for importing the
> contest's files, below the import.

The upload period is the days on which the contest's files had to be first uploaded to Commons:
a **First day** and a **Last day**, both included, and the contest's **Timezone**, in which the
days start and end at midnight (`Europe/Kyiv` by default).

You choose the timezone from a list of timezone names, each with its current offset from UTC and
its abbreviations, such as `Europe/Kyiv (UTC+02:00, EET/EEST)`. Type a city, an offset or an
abbreviation (`Kyiv`, `+02`, `EEST`) to find it. Fill both days, or leave both empty for no
period; the last day can't be before the first. **Save upload period** saves them.

<img src="images/admin-upload-period.png" alt="The Upload period section: First day and Last day set, the Timezone Europe/Kyiv, and Save upload period" width="1280">

A round uses the period only when its [Upload dates](round-files.md#a-upload-dates) are set to
**Use contest upload dates**, and takes it when the round is saved. Changing the period or the
timezone later doesn't change a saved round: a new round, or re-applying a round's filters while it
is waiting for review, takes the new values. Contests created before this setting have no period.

<a id="a-image-cache"></a>
## The local image cache

> **For admins.** The section **Local image cache** is at the bottom of the page for importing the
> contest's files and of an existing round's **File rules**.

The tool shows the files' thumbnails from its own server, not straight from Wikimedia Commons. The
first time a thumbnail is needed, the tool fetches it from Commons and keeps a copy: the local
image cache. Later views of the gallery come from that copy, so they are faster and don't depend
on Commons answering at that moment. The large view's big images are not kept: they would take most
of the disk.

The tool's operators set up the cache on the server (where it is kept and how fast it may
download from Commons). Admins don't have to do anything for it to work: a gallery fills it as it is
viewed. **Download images locally** fills it ahead, so that the jurors' first views are fast too:

- on the page for **importing the contest's files**, for all the contest's files;
- on an existing round's **File rules**, for that round's files only, for example before you start
  the round.

<img src="images/admin-image-cache.png" alt="The Local image cache section with its Download images locally button" width="1280">

Press the button once: the download runs in the background and the page stays where it is. The
line above the button shows the progress, for example "1200 / 4800 downloaded (25%) – 9.8 img/s –
ETA 6m 7s – running…", and then "– done". It also counts files it couldn't fetch: renamed or
deleted on Commons, and other errors. A renamed file is fetched again under its new name. You can
leave the page; the download goes on, and the line shows its state when you come back. Pressing the
button again while a download runs doesn't start a second one.

When there is nothing to fetch, the line says why, with the time it checked: "All 4800 images
are already cached (checked …)" or "No images to download (checked …)". The second one means the
contest or round has no images to cache: no files yet, or only videos and other files without a
thumbnail of their own. A download that also found files already cached adds how many ("– 300
already cached"). **Download failed** means the download couldn't run: try again, and if it fails
again, tell the tool's administrators.

<a id="a-thumb-switch"></a>
### Standard thumbnail sizes

A newly added contest uses Wikimedia's standard thumbnail sizes from the start: these look sharper
on high-density screens (most phones and many laptops). A contest added before the tool did so keeps
the sizes the tool has always used, unless its admin switches it to the standard sizes. Below **Download images locally**, the section says which sizes the contest uses.

**Switch to standard sizes…** opens a page that says first what the switch costs: how many of the
contest's files need their standard sizes, how many of those it downloads from Commons and about
how long that takes, and about how much more disk they take. The other files are scaled on the
server from the thumbnails it already keeps. Press **Switch to standard sizes** there to start it.
If the server has just restarted, the page asks you to try again in a minute: it counts once the
cache has been read.

The switch runs in the background, like an import: the section shows its progress, with
**Cancel**. The contest's pages keep the current sizes until it finishes, then ask for the standard
ones; a cancelled switch changes nothing. A switch that failed stays in the section with **Retry**,
and a cancelled one is shown there too, above the link that starts a new one. A file renamed on
Commons is fetched under its new name; one deleted there keeps the thumbnails the server has; any
other file it couldn't fetch is counted and fetched when a page first shows it. Once a contest has switched, **Download images locally** fills the standard
sizes.

A switched contest's section offers **Switch back to legacy sizes** (unless a switch is running).
It takes effect at once: the contest's pages ask for the earlier sizes again. Most files are
already on the server; the rest (files imported after the switch, or not shown before it) are
fetched as pages show them. The standard sizes stay on disk, so switching to them again later
downloads little.

