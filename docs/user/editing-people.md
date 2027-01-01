# Changing people's accounts

How to change a person's account, read the log of account changes, and find and join duplicate
accounts.

<a id="a-edit-person"></a>
## Changing a person's account

The pencil opens the page **Edit user**. As an admin, you can change, for members of the current
contest:

- the **Role** in this contest (the text under it says which roles make the person's own photos
  conflicts of interest). <a id="a-last-admin"></a>The contest's only admin keeps the role **Admin**,
  also as their own change: make someone else an admin first, or ask root. Another account counts
  as an admin by a series grant only if the grant gives Admin in this contest: it is live and
  starts no later than the contest's year. A person whose role you change from **Juror** isn't made a juror
  of a round any more: a round created, **Distribute** on a round's review, **Add juror…** and
  **Reassign files…** leave them out or refuse, also when that page was open before the change. In
  a round they are already a juror of, they keep their files and can still be given new ones (when
  files are added to the round, for example) until you [pause them](round-jurors.md#a-pause-juror)
  there. A change between **Juror**, **Organizer** and **Admin** works at once, and the person
  keeps their password. A change to one of these from a role without access (**No role**, **Board**,
  **Audit committee** or **Staff**) waits for an invitation if the person has a password but hasn't
  proved their email: send it, or create a [link to share](invitations.md#a-share-link), on the
  users page;
- the **Full name** and the **Wiki account** (a valid wiki name that no other account has; it
  is marked unverified);
- the **Email**. The change takes effect at once, even for a person who has a password: they keep
  the password and sign in with the new address, which is unverified until they use an invitation
  or a password link sent to it. They are signed out everywhere. If the old address was verified,
  it gets a short email saying that you changed it (the new address partly hidden). The email
  can't be changed to another account's address, nor removed from an account that has a password.
  A person's own email change, on their profile, takes effect only once they follow the link
  mailed to the new address. If [your site sends no email](invitations.md#a-no-email), only an admin
  or root changes an address, and nobody is told by email;
- <a id="a-edit-send-invitation"></a>**Send an invitation email**, unticked by default: ticked, the person gets an invitation at the
  (new) address; unticked, nothing is mailed to it. If the account can already sign in (with a
  password, or with Google or Wikimedia) and an admin set its address, only someone who may set
  its password can send it an invitation (also with **Send the invitation again**, or by adding it
  to another contest), as for a [link to share](invitations.md#a-share-link). A fellow admin, for
  example, can't; ask root. This stops once the person uses a link sent to the address, or root
  sets the address;
- the **Password**, with **Set password**, where you may: see [Setting another person's
  password](signing-in.md#a-passwords). It is not shown for a person whose passwords are [switched
  off](signing-in.md#a-contest-passwords). Set it and change the email in separate saves;
- <a id="a-change-comment"></a>a **Comment for the log**, optional: it is shown with this save's changes under
  [Account changes](#a-account-changes).

<img src="images/admin-user-edit.png" alt="The Edit user page as an admin sees it: Full name, Wiki account, Email, Send an invitation email, Role and its help, Language, Set password, Comment for the log, Save, and Set-password links" width="450">

The page stays with the contest you opened it in: if you open another of your contests in a second
tab, saving still changes the role in the first one. If the person was removed from that contest
meanwhile, nothing is saved.

If someone else changes the email after you open the page, your save keeps their address if you
didn't touch the field, and refuses your edit if you did: reload the page.

If the person is also in a contest you don't administer, you can change only their role in your
contest.

**Set-password links**, on this page, lists the person's latest invitations and **New password**
links with their status. The users page lists them too, under [Invitations and password
links](invitations.md#a-pending), except a link made in another contest: an admin sees that one
only here.

Root sees more on this page, such as the checkbox **Root (every contest)**: see [What only root
can do](root.md#a-root).

<a id="a-wiki-account-taken"></a>
### A wiki account another account has

If you type a wiki account that another account already has, nothing is saved, and the page shows
**Other accounts with the wiki account** … above the form. Often it's the same person, who
already has an account from another contest or an earlier year. Some wiki accounts are on several
old accounts; up to 10 are shown, none chosen for you.

Each account shows what the search shows (see [Finding an existing
account](people.md#a-find-account)):

- its name;
- its email, in full only if it is in your contests, otherwise masked;
- its wiki account;
- the contests of yours it is in, with its role;
- its **votes, comments and rounds in your contests** (root: in all contests), so you can tell an
  account in use from an empty one.

Root accounts are not shown to admins; the panel says when some accounts are not shown.

- **Add that account to this contest instead** adds the other account, with the role you pick
  (the role you chose in the form), exactly as **Add to this contest** in the search (see [What
  adding an existing account does](people.md#a-add-existing)). **Send an invitation email** and
  **Tell its owner by email** are unticked by default; nothing is mailed unless you tick one. Its
  owner sees a notice in the tool either way. An account already in this contest shows its role
  instead.
- **Retire the account being edited** (unticked; next to each **Add that account to this contest
  instead**) also retires the account you were editing, once the other account is added: for one
  person who ended up with two accounts. See [Retiring the account being
  edited](#a-retire-account).
- **Keep them separate** puts the account's wiki account back as it was and hides the panel; your
  other changes in the form stay, and nothing is saved until you press **Save**. Nothing is
  recorded: the next time someone types that wiki account, the panel shows again.

Unless you tick **Retire the account being edited**, the account you were editing stays as it was.
Each time the panel is shown, the log records your account and the number of accounts shown, as for
a search.

<a id="a-retire-account"></a>
### Retiring the account being edited

**Retire the account being edited** is offered only for an empty account: no votes, no rounds, no
comments, no linked Google or Wikimedia sign-in, no API token. If the account can't be retired,
the panel says why instead of offering the checkbox.

Retiring the account:

- removes it from its contests;
- revokes its invitations and links;
- frees its email address, so the person's other account can take it;
- ends its sessions, and nobody can sign in to it again.

It can't be undone here, and no mail is sent.

Admins may retire an account only if it is a member of (or invited to) this contest and they are
an admin of every contest it is in. Only root can retire an admin's account. Nobody can retire
their own account.

If a round in one of its contests is running a job (getting its files or adding a juror), wait for
the job to finish. A round waiting for review doesn't block retiring.

If the account you were editing has another wiki account, the panel says that the
conflict-of-interest filter will check the added account's wiki account instead. The account
change log shows **Account retired** on both accounts, each naming the other.

<a id="a-account-changes"></a>
## Account changes

Every change an admin or root makes to someone else's account is logged, and the use of a link
that sets a password:

- the email, old and new;
- a password set: by an admin or root with **Set password**, or by the person with an invitation
  or a **New password** link. The person's own entry says the kind of link under **To**, and how
  it was given, **By email** or **Link to share**, under **Email**: so you see whether the person
  used their link;
  <!-- not offered yet (built, providers not set up): the entry of a link accepted with either.
  If they used Google or Wikimedia instead of a password, the entry is **Link accepted with Google or
  Wikimedia**, with the same details;
  -->
- a role change;
- the name and the wiki account;
- accounts created;
- invitations and links to share, and whether an email went out.

Each entry shows who made the change, when, and the optional comment. The button **Account
changes** on the users page lists the contest's changes, the newest first; a person's **Edit
user** page lists theirs. Only the contest's admins and root see them: they show email addresses.
Root sees every change of an account on its edit page, also those made in other contests. A link's
use is logged in the contest the link was made in, if the person is a member of it (an invitation:
always); otherwise, as for root's mailed **Reset password** link, made outside any contest, only
root sees it.

<a id="a-duplicates"></a>
## Possible duplicate accounts

The same person may have several accounts: one from an earlier year or another contest, created
under another email. **Possible duplicates**, on the users page, lists the groups of accounts that
look like one person's by one of two signs only:

- the **same wiki account**, written in any letter case, with or without `User:` and with
  underscores or spaces (`Anna K`, `anna_k`);
- the **same verified email**: one account's proven address is the address of another account's
  Google or Wikimedia sign-in. Root's report only, for now.

Nothing else pairs accounts: not the same name, and not working in the same round.

A group is listed in your contest's report if one of its accounts is a member of the contest or
worked in it. The report shows every account of the group, as the search shows it (see [Finding
an existing account](people.md#a-find-account)):

- the email in full only for accounts in your contests, masked otherwise;
- only the contests of yours each is in, with its role there;
- a link to the edit page of the contest's members.

Root accounts are not shown. Root sees every group, across the contests and outside them, from the
**Users** page of all contests. The report changes no account and mails no one.

**Keep separate** records that the accounts are different people, or that one person keeps
several accounts on purpose (a screening round may give one person several juror accounts, each
with its own share of the files). The pair is then never listed again, for you or anyone else, and
there is no undo in the tool.

In a group of three or more:

- **Keep separate from the others** on an account's row keeps that account apart from the rest of
  the group (for example, a person's extra juror account for a screening round);
- **Keep all separate** keeps every pair apart.

The other accounts stay listed as a group as long as two of them are not kept apart. Two accounts
kept apart can stay in a group while a third account links them; the report then says so.

Only root, or an admin of every contest the group's accounts are in or worked in, can keep them
separate. An account that is also in a contest you don't administer shows the group without the
buttons. If the group changed since you opened the page (someone kept a pair apart meanwhile),
nothing is recorded and the page says so. Each Keep separate is logged with your account and the
accounts' ids.

<a id="a-join"></a>
## Joining two accounts

When the accounts of a group are one person's, **Join…** on the group (in the report, next to
**Keep separate**) opens the join's page; **Join the two accounts…** in the Edit user panel (when
another account has the wiki account you typed) opens it for those two accounts. Only root, or an
admin of every contest each account is in or worked in, sees these links and the page; an account
in no contest is joined by root only.

1. **Choose the account to keep.** Nothing is chosen for you. If only some of the accounts have an
   email their owner proved (verified, not set by an admin), only those can be kept. Press **Show
   what joining would do**.
2. **Check the preview** of each other account joining into the one kept:
   - **Contests:** each account's role in each contest and the role after; where both have one, the
     role with more access is kept (admin, then organizer, then juror, then the roles without
     access; *no role* loses to any other).
   - **Rounds:** each round of the account retired, both accounts' files, votes and votes set aside
     there, and the round's juror after (active if either was; a row where one of the two was
     paused is marked). Where both accounts have the same file unrated, it is one assignment: one
     stays (**Assignments merged**).
   - **Collisions:** a file both accounts voted on in the same round (or one's vote and the other's
     set aside). **Any collision stops the join**: a join never drops a vote. A file only one of
     them rated, the other having it unrated, is not a collision: the vote is kept. Resolve the
     collisions by hand first. They happen mostly where one person was given two juror accounts on
     purpose; then keep the accounts separate.
   - **What else changes:** the conflict-of-interest filter (the account kept keeps its wiki
     account, or takes the other's if it has none; a name stays verified only if the account that
     proved it is the one it came from), comments moved, the account's Google or Wikimedia sign-ins
     unlinked (their holder links them again from the account kept, after signing in to it), both
     accounts' API tokens and unused links revoked and their sessions ended.
   - The preview says why the join can't start, if it can't:
     - a collision;
     - an account in another join;
     - a juror being added to a round of theirs;
     - a round of theirs being distributed;
     - a round of theirs waiting for review (finish or cancel the review first);
     - a round job in a contest of the account retired;
     - the account retired is an admin (only root can join it), is your own, or is not a member of
       this contest (start from the report of a contest it is in).
3. **Tell both owners by email** is unticked: no mail is sent unless you tick it (the addresses
   masked, no link). Press **Join #… into #…**. In a group of three or more, join one account at a
   time into the one kept.

The join runs in the background, round by round; its page shows the progress and, when done, what
moved. From its start the account retired can't sign in. While a join runs, neither account can be
added to a round or a contest, accept an invitation, or have its role or password changed.

- **Cancel**: until the join's first round has moved, stops it with nothing moved. After that it
  can't be cancelled.
- **Retry**: if the join fails (for example, a round was getting its files or a new juror), fix
  the cause and press **Retry**. If the person who started the join is no longer an admin of every
  contest of both accounts, the retry finishes it for you, if you are.
- **Abandon** (root only): instead of a retry. What moved stays with the account kept, the other
  account is not retired, and both can be used again.

When the join is done, the other account is retired (as with [Retire the account being
edited](#a-retire-account): its email freed, nobody signs in to it again), its votes outside every
round's results stay with it, and the account change log shows **Account joined** and **Account
retired** on both accounts. It can't be undone.
