<a id="a-sign-in"></a>
<a id="signing-in-to-the-jury-tool"></a>
# Signing in

How everyone signs in to WLX Jury and signs out, how long a session lasts, how admins set another
person's password or switch passwords off for a contest, and root's API tokens. The parts only admins or root use are marked.

<a id="j-invitation"></a>
## Accepting your invitation

You don't sign up yourself. An admin of your contest adds you, and you get an email,
**Invitation to the … jury**, with a link. Or the admin sends you the link themselves, as on a site that sends
no email.

Open the link within the number of days the email says; a link from the admin works for 7 days. A page, **Accept your invitation**, asks
you to choose a password. Type it in **New password** and again in **Repeat your password**, then
press **Set password and sign in**. Your email address is your login from then on.

<img src="images/juror-set-password.png" alt="The page Accept your invitation: New password, Repeat your password and Set password and sign in" width="664">

If the page says **This link cannot be used**, the link has expired or has been used
already. Ask your contest admin to send you a new one.

If you already have an account in the tool, for example from an earlier contest, the
contest admin may add you to the new contest directly. You then sign in as before and find the
new contest in the contest menu at the top of the page.

<!-- not offered yet (built, providers not set up): the section "Accepting it with Google or Wikimedia".

<a id="j-invitation-provider"></a>
### Accepting it with Google or Wikimedia

If the page also shows **Sign in with Google** or **Sign in with Wikimedia**, you can press one of
them instead of choosing a password. Go on only if the link was meant for you, because the account you
sign in with is then tied to this jury account. The page names the contest the link was made in, if
there is one.

- Use any Google or Wikimedia account you have. Its address doesn't have to be the one you were
  invited at.
- You are signed in, and you stay signed in, as if **Keep me signed in** were ticked. From then on
  you sign in with the same button.
- If your jury account already had a password, it stops working, and your other sessions are signed
  out. The page says so before you press the button.
- If you cancel at Google or Wikimedia, the tool says **Sign-in was cancelled.** Nothing has changed:
  open your link again, and use another account or a password.
- If the tool says **This account is already linked to another jury account.**, open your link again
  and use another account or a password.

The same goes for a link to set a new password.

If the page shows only the buttons, and says **Passwords are switched off here. Sign in with one of the
buttons.**, your account can't use a password: accept the link with one of them.

If you can't use that Google or Wikimedia account any more, ask your contest admin for a new link. If
your jury account has no email address, the admin may have to add one first.
-->

<a id="j-password"></a>
## Signing in with your password

On the sign-in page, type your email address (or your wiki user name, if your contest admin
set one for you) and your password, then press **Sign in**.

<img src="images/juror-sign-in.png" alt="The sign-in form: Login, Your password, Keep me signed in, Sign in, and the Brightness buttons" width="664">

**Keep me signed in** is ticked by default. On a shared computer, untick it and choose
**Logout** before you leave (see [Signing out](#j-sign-out)): closing the browser may not sign
you out, because some browsers restore the session when they start again. Setting your password
from an invitation or a link also signs you in and keeps you signed in, as if the box were
ticked.

If the tool says **Invalid user or password**, check both and try again. If you have forgotten
your password, ask your contest admin for a link to set a new one. The link opens a page, **Set a
new password**. Your old password works until you use the link.

A password set before version 26.11 stops working about three months after the update. The tool
then says **Invalid user or password** even when you typed it right.

If several jury accounts have the same wiki user name, signing in with that name doesn't work.
Sign in with your email address instead.

<a id="a-password"></a>
**Admins:** a person signs in with the wiki user name only if you set one for them. When a password
set before version 26.11 has stopped working, send the person a link to set a new one from the
users page.

<a id="signing-in-with-wikimedia-or-google"></a>
<a id="when-one-wiki-name-has-several-jury-accounts"></a>
<!-- not offered yet (built, providers not set up): the sections "Signing in with Wikimedia or Google" and "When one wiki name has several jury accounts".

## Signing in with Wikimedia or Google

Some installations also show **Sign in with Wikimedia** and **Sign in with Google** above the
password form. If you don't see these buttons, only the password works there.

These buttons sign you in to the jury account you already have. They never create one. If the
tool says **No jury account matches this account**, ask your contest admin to invite you, or sign
in the way you did before and link the account on your profile, as the next paragraphs describe.
They keep you signed in, whether **Keep me signed in** is ticked or not: on a shared computer,
choose **Logout** before you leave.

Google sign-in finds your account by itself only for a Gmail or Google Workspace address. For
another address, accept the invitation first, then link Google on your profile. After that you
can sign in with it.

To link an account, open your **Profile** from the person icon at the top right. Under
**Linked accounts**, press **Link** next to Google or Wikimedia. **Unlink** removes the link
again and signs out your other sessions. If it is your only way to sign in, the page says so next to
the button: after unlinking it, you need a new invitation from your contest admin. Root can't unlink their only one.

Setting a new password from a link (or accepting an invitation) unlinks your Google and
Wikimedia accounts, except the one you accept the link with. To use the others again, sign in and
link them again on your profile.

When you link a Wikimedia account and your jury account has no wiki account yet, a page
**Set your wiki account** asks whether to use that Wikimedia user name. Press **Use it** to
confirm.

### When passwords are switched off

Your contest's admin, or the operators of the tool, may switch passwords off. You then sign in with
Google or Wikimedia only:

- You stay signed in where you are. Only the next sign-in needs Google or Wikimedia, so link one on
  your **Profile** now if none is linked.
- Your password is refused with **Invalid user or password**, like a wrong one. If you are in another contest
  where passwords are switched on, your password still works, in every contest of yours.
- If you can't sign in, ask your contest admin for an invitation, and accept it with Google or
  Wikimedia.

### Changing your email address or password without a password

If your jury account has no password, or may not use it, your **Profile** doesn't ask for a **Current
password**. Press **Confirm with Google** or **Confirm with Wikimedia** there and choose the account you
have linked. For the next 10 minutes you can change your email address, and set a password if your
account may use one. If no account is linked yet, link one first.

An email address nobody has confirmed (your account shows it as unverified) stays unverified when you set
your first password. You then can't link another account until an invitation mailed to the address is
accepted, and another contest that adds you by it invites you first.

## When one wiki name has several jury accounts

Some people have more than one jury account with the same wiki user name, for example from
different years. When you sign in with Wikimedia, the tool then shows **Choose your jury
account**, with one box per account:

- An account you can choose at once shows **No email** and its contests, with your role in
  each. **This is my account** signs in to it.
- An account with a password or an email shows its email, partly hidden, and **No contests**:
  its contests are not listed there. Prove that it is yours in one of these two ways:
  - type its password under **Its password** and press **Choose with its password** (not shown for an
    account whose passwords are switched off);
  - or press **Mail me a link**, which sends a link to that account's email address. Open it in
    the same browser, within the minutes the email says, and press **Confirm**. A site that sends no
    email doesn't offer this.

If the page then says **This account cannot be chosen here: ask your contest admin.**, that
account can't be used to sign in: ask your contest admin which account to use.

(screenshot to add: the "Choose your jury account" page with two accounts)
-->

<a id="j-sign-out"></a>
## Signing out

Open the person icon at the top right and choose **Logout**.

On a shared computer, sign out before someone else signs in.

If a sign-in page was left open and someone signs in from it while you are still signed in,
nothing changes: you stay signed in, in the same contest, and the tool shows **You are already
signed in as** your name, with **Continue** and **Logout**. To sign in with another account, sign
out first. Then reload your other open tabs before your next vote.

To sign out on every computer and browser at once, open your **Profile** and press **Sign out
everywhere** under **Sessions**. Changing your password does this too, except in the browser
you changed it in.

<img src="images/juror-profile.png" alt="The Sessions section of the profile, with Sign out everywhere" width="426">

<a id="a-sessions"></a>
## How long a session lasts

A session ends after 30 days without use, and at the latest 365 days after sign-in. The
operators can change both limits.

To end all your sessions yourself, see [Signing out](#j-sign-out). Root can end the sessions of
any account with **End sessions** on its edit page.

<a id="a-passwords"></a>
## Setting another person's password

> **For admins and root.**

Nobody can see a password. There are three ways to give a person a new one:

- **Set password** on the person's edit page: you type the password and give it to the person
  yourself, in person if you can.
- A link to share: you pass it on and the person chooses the password
  ([Sharing a link](invitations.md#a-share-link)).
- A mailed link: root mails one from the person's edit page (**Reset password**). An admin can
  send an unverified member the invitation again, which also mails a link. A site that [sends no
  email](invitations.md#a-no-email) has neither, only links to share.

<a id="a-passwords-who"></a>
### Who can set a password

The field **Set password** is shown, and accepted, only where you may create a link to share for
a reset (see [Sharing a link](invitations.md#a-share-link)):

- root: for any account;
- a contest admin: only for an active **Juror** or **Organizer** of their contest whose every
  contest is one they administer; never for root, another admin or themselves.

Anyone else's attempt is refused.

It is not shown for a person who may not use a password, because passwords are [switched
off](#a-contest-passwords) for them: send them an invitation instead. For the same reason no **New password**
link can be mailed or shared for them.

Nobody, root included, can set a password for a person with no email if:

- Wikimedia sign-in is set up: they sign in with their wiki account, and the page says so;
- they have no wiki account;
- or several accounts share their wiki account.

Change your own password on your profile, with your current password.
<!-- not offered yet (built, providers not set up): without a current password.
An account without a password confirms with a linked Google or Wikimedia account instead.
-->

<a id="a-passwords-effect"></a>
### What setting a password does

Setting a person's password is the same as the person using a link to share:

- the new password works at once, and the old one stops working;
- the person is signed out everywhere, and their tokens for the tool's application programming
  interface ([API tokens](#a-api-tokens)) stop working;
- their **email and wiki account are marked unverified**: if another contest then adds the
  person by their email or wiki account, they get an invitation by email first, and accepting a
  mailed link verifies the address again (an add with [Add people from another of your
  contests](people.md#a-add-from-contest) adds them at once all the same). On a site that [sends no
  email](invitations.md#a-no-email) they get a link to share instead, which doesn't verify the address;
- their linked Google and Wikimedia accounts are unlinked;
- their unused links (invitations, password and email-change links) stop working. If the person
  had a pending invitation to a contest you administer, they get its role now.

Leave the field blank to keep the current password. A password can be at most 72 bytes (72 Latin
letters, fewer in other scripts).

Change the email or the role and set the password in separate saves. The password is set after
the rest of the form is saved. If the person's account changed meanwhile so that you may no
longer set it, the page says that your other changes were saved and the password was not.

The security log records each password you set, with the accounts' ids. The person can then
change the password on their own profile.

<a id="a-contest-passwords"></a>
## Switching passwords off for a contest

> **For admins and root.**

A contest's members can be made to sign in with Google or Wikimedia only. Open **Passwords in this
contest** on the users page and press **Switch passwords off**. This is possible only where the tool offers
Google or Wikimedia sign-in; otherwise the page says so and has no button.

The page first lists the **active members with no way to sign in without a password**:

- **has only a password**: they signed in with a password so far. Ask them to link Google or Wikimedia
  on their profile before you switch. A person whose email address isn't confirmed can't link one: send them an
  invitation instead;
- **has no sign-in yet**: they never signed in, or have no way in any more: their old password expired, their accounts
  were unlinked, or the account they linked is at a provider this address doesn't offer. Send them an invitation,
  before or after you switch.

Ask the people you invite before the switch to accept with Google or Wikimedia, not with a password, which would stop
working when you switch.

Someone you didn't reach before the switch gets back in with an invitation. It needs an email address: a person who
has only a wiki account and a password can't sign in with Wikimedia by that wiki account, so add their address on
their edit page first, then send the invitation from the users page. They accept it with Google or Wikimedia. If you
can't send it, ask root.

If you are on the list yourself, your row says **you**: link an account first, or you may not get
back in. The list leaves out a person added by their wiki account whose first sign-in with Wikimedia will
find their jury account. It can't tell whether a confirmed email address belongs to a Google or
Wikimedia account: such a person may be able to sign in although they are listed.

What switching off does:

- nobody is signed out and no password is deleted: **Switch passwords on**, on the same page, lets
  the members use the passwords they had;
- a member's password is refused at the sign-in page, and their Set password field and **New password** links are
  gone. An invitation sent before works, with Google or Wikimedia only;
- a member who is also in another contest with passwords switched on can still use their password,
  in this contest too. An invitation to such a contest counts as well, if it would give them a
  role. Retired contests count like any other;
- root's own password always works, unless passwords are switched off for the [whole
  installation](root.md#a-installation-passwords).

A new contest starts with passwords switched on. Root sees who switched them and when in the contest's
change log, on its **Series and status** page.

<a id="a-wikimedia-google"></a>
<!-- not offered yet (built, providers not set up): the section "Wikimedia and Google".

## Wikimedia and Google

If the tool's operators set them up, the sign-in page has **Sign in with Wikimedia** and **Sign
in with Google**. They sign a person in to the account they already have, and never create one.
The tool finds the account by the email address the provider confirms: for Wikimedia, the
person's confirmed email there; for Google, only a Gmail or Google Workspace address. The
account's email must be verified (an accepted invitation or link), or the account has no
password and a live invitation or password link to that address, which the sign-in then
accepts. Wikimedia also finds an account by its wiki account, but only one with no email and no
password that nobody has ever signed in to. A person can also **Link** the provider on
their own profile under **Linked accounts**, and **Unlink** it, which signs out the account's
other sessions.

When the same wiki account is on several jury accounts, the person chooses their account on the
page **Choose your jury account**, with its password or a link mailed to it. See [When one wiki name has several
jury accounts](#when-one-wiki-name-has-several-jury-accounts).

Some changes unlink accounts, as the account may be changing hands:

- changing a person's wiki account unlinks their Wikimedia account (the name may now be
  someone else's), but not Google;
- changing the email of an invitee who has not set a password yet unlinks both, and sends a new
  invitation;
- **Reset password** (root), setting a person's password, and the person accepting an
  invitation or a password link unlink both, except the account a link is accepted with.

Changing the email of a person who has a password unlinks nothing: the new address takes effect
when they follow the link sent to it.

Operators set the providers up in the [OAuth reference](../oauth.md).
-->

<a id="a-api-tokens"></a>
## API tokens

> **For root.**

Only root sees the **API tokens** section on their profile. Command-line tools use a token to
work with the tool through its API. The API offers only a few actions so far, almost all of them
for root only, so nobody else can create a token yet.

A token acts with its owner's roles: keep it secret. Ending sessions doesn't revoke tokens: the
owner revokes them on the profile, and root on any account's tokens page.

A token's **Access** is chosen when it is created:

- **Full** (the default): reads and writes, from anywhere;
- **Read-only, from the server only**: for the diagnostics tool `wlxjury-diag`, run on the server
  over ssh. It only reads, and is refused on anything sent through the website.

Both token lists show each token's access.

Root and the contest's admins can also read the contest's health report (**Contest health**)
through the API, as they can open the page.
