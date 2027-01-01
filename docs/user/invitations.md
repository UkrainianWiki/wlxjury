<a id="a-invitations"></a>
# Inviting people

How invitations work, how to see and resend them and the other links that set a password, how to
share a link yourself, and the contest's greeting. If the email doesn't arrive, create a [link to share](#a-share-link) and pass it on
yourself.

<a id="a-invitation-email"></a>
## The invitation email

A new member gets an email, **Invitation to the … jury**, with a link that is valid for 7 days.
When the contest uses its own greeting message, the email is **Welcome to … jury** instead, with
the greeting's text and the link (see [The greeting](#a-greeting)).

The person opens the link, chooses a password on the page **Accept your invitation**, and is signed
in. The email address is their login. The role applies once the invitation is accepted. See
[Accepting your invitation](signing-in.md#j-invitation).

<!-- not offered yet (built, providers not set up): accepting the invitation with either.

The page also has **Sign in with Google** and **Sign in with Wikimedia**. The person can accept the
invitation with either, without choosing a password. Any account of theirs will do, whatever its
address: it doesn't have to be the address you invited.

If the person may not use a password (see [Switching passwords off for a
contest](signing-in.md#a-contest-passwords)), the email and the page speak only of Google and Wikimedia,
and the page has no password form.
-->

<a id="a-pending"></a>
## The invitations and password links list

Under the users table, **Invitations and password links** lists each person's latest invitation
into the contest and their latest **New password** link, if it is still active or is from the
last 30 days. A **New password** link is root's mailed **Reset password**, or a link made with
**Create a link to share** on the person's edit page. The list shows:

- the **Email** and the **Role**;
- the **Link**: **Invitation** or **New password**;
- how it was **Sent**: **By email** or **Link to share**;
- its **Status**: **active**, **used**, **expired** or **revoked**, with the time, so you can see
  whether the person got it.

For an active invitation:

- **Send the invitation again** mails a new link;
- **Create a link to share** makes a link to pass on yourself, if you may (see [Sharing a
  link](#a-share-link));
- **Cancel** cancels it: the link stops working.

For a **New password** link, **Edit user** opens the person's edit page, which has the other
actions. An active one also has **Create a link to share**, if you may.

As an admin, you see the **New password** links of your contest's members that were made in your
contest, or by root outside any contest: the same links as on their edit page, without those of
other contests. Root sees the latest **New password** link of every member and invited person.

When the person uses a link, their [Account changes](editing-people.md#a-account-changes) show
**Password set**, except for root's mailed **Reset password** and a link root made in a contest the
person is not a member of: only root sees those.

<!-- not offered yet (built, providers not set up): what the log shows then.

If the person accepted the link with Google or Wikimedia, it is **Link accepted with Google or
Wikimedia** instead, seen by the same people.
-->

If a person's invitation expired, send it again with **Send the invitation again**, the envelope
button next to the person in the users table. That button doesn't renew a **New password** link:
for an expired one, open the person's edit page and press **Create a link to share** again (root
can also mail a new one with **Reset password** there).

<img src="images/admin-invitations.png" alt="The list of invitations and password links, with each link's kind, how it was sent and its status" width="1280">

<a id="a-share-link"></a>
## Sharing a link instead of mailing it

When an email doesn't arrive, or you prefer to pass the link on yourself, you can create a link
to set a password and give it to the person directly, for example in a message.

<a id="a-share-link-where"></a>
### Where to create a link

For an invitation not yet accepted, press **Create a link to share** on the users page (in the
list **Invitations and password links**, or next to the person). To reset a password, open the
person's edit page and press **Create a link to share**, or press it on the person's active **New
password** link in that list.

<a id="a-share-link-who"></a>
### Who can create a link

- **Root**, for any account.
- **A contest admin**, in their contest, if all of these hold:
  - the account is a member or a person invited into the contest; for a reset, an active member;
  - the account is not root or the admin themselves, and has only the roles **Juror** or
    **Organizer**. An invitation's link also works for a new
    **Admin**: someone who has never been able to sign in (no password yet, and no Google or
    Wikimedia sign-in linked), or someone who isn't an admin yet and whose **Admin** role waits for
    an invitation.
    An admin who already has a sign-in gets a link from root only;
  - every contest the account belongs to, has worked in or is invited into is a contest the admin
    administers.

A person who may not use a password, because passwords are [switched
off](signing-in.md#a-contest-passwords) for them, gets no link to reset one: send or share an invitation
instead.

A person who has no email can get a link only if they have a wiki account no other account has
(it is their login), and only while Wikimedia sign-in is not set up for the tool. Once it is set
up, they sign in with Wikimedia instead, the page says so, and a link already shared with them
stops working. A person with neither an email nor a wiki account of their own can't get a link.

<a id="a-share-link-how"></a>
### How a shared link works

- The link is single-use: it works once, for the account it was made for. It expires like a
  mailed one, and the page shows **Expires**.
- It is shown once, on the page **A link to set the password** (**A link to set a password or sign in**
  where the link also works with Google or Wikimedia, **A link to sign in** where it works only with
  them), with a **Copy** button.
  Reloading or resubmitting that page creates a new link and the one you copied stops working. If
  you lose a link, create another.
- Creating a link cancels the account's earlier unused links of the same kind, mailed ones too,
  so an account has one active link at a time.
- The list **Invitations and password links** and the person's edit page show each link's status
  (**active**, **used**, **expired** or **revoked**) and whether it was sent **By email** or is a
  **Link to share**.
- You can still mail the invitation or the reset link.

<a id="a-share-link-use"></a>
### What using the link does

The person chooses a password and is signed in. For a reset, it signs out every other session of
the account, and the old password works until the link is used. The person's [Account
changes](editing-people.md#a-account-changes) then show **Password set**, by the person, with the
kind of link (for root's mailed reset, to root only).

<!-- not offered yet (built, providers not set up): using the link with either.

The person can also sign in with Google or Wikimedia there instead of choosing a password. An old
password then stops working too: the account has none. The Account changes show **Link accepted with
Google or Wikimedia** instead.
-->

A shared link doesn't prove that the person owns the email, because anyone who has it could use
it. So using it **marks the email and the wiki account unverified**: if another contest then adds
the person by their email or wiki account, they get an invitation by email first. Accepting a mailed
link verifies the address again. An admin who adds them with [Add people from another of your
contests](people.md#a-add-from-contest), from a contest where they are a Juror, Organizer or Admin,
adds them at once all the same.

<!-- not offered yet (built, providers not set up): a shared link used with either.

If the person used a shared link with Google or Wikimedia, the account has no password, and another
contest that adds them by their email adds them at once, without an invitation. Nobody has
confirmed that address, so check that the link reached the right person. Until the link is used,
anyone who has it can take the account with their own Google or Wikimedia account.
-->

Treat the link like a password: anyone who has it can set the account's password until it is
used. Pass it on to the person only, and not in a public place.

<img src="images/admin-share-link.png" alt="The page that shows a link to share once, with its Copy button" width="770">

<!-- not offered yet (built, providers not set up): the section "When a person can't use their Google or Wikimedia account any more".

<a id="a-lost-provider"></a>
### When a person can't use their Google or Wikimedia account any more

Create a new link for them, if you may (see [Who can create a link](#a-share-link-who)), or ask root
to mail one (**Reset password**): they accept it with another account or with a password. If
passwords are switched off for them, send or share an invitation instead.

If the account has no email and Wikimedia sign-in is set up, no link can be made for it. Type the
person's email on their edit page and save first, then create the link. Saving a new email signs the
person out and unlinks their Google and Wikimedia accounts.
-->

<a id="a-no-email"></a>
## When your site sends no email

Some sites send no email at all. The users page then says so under the table, and nothing on it offers to
send an email: no **Send an invitation email**, no envelope button, no **Tell its owner by email**.

- People get in with a [link to share](#a-share-link) that you create and send to them yourself. Who may
  create one, and for whom, is the same as on other sites.
- If you can't create a link for somebody, for example because they are also in a contest you don't
  administer, their row says to ask root. Someone who joined at once signs in as they do in their other
  contest. Someone whose role waits for an invitation needs a link from root, even if they can sign in.
- A link you share doesn't prove an email address, so a new person's address stays **unverified**, and a verified
  one becomes unverified once its person uses such a link. They sign in as before, but can't link Google or Wikimedia
  on their profile. If they have a password, a role in a contest where they have none waits for a link, unless
  you [add them from another of your contests](people.md#a-add-from-contest).
- People added see a notice in the tool when they next sign in. Nobody is told by email of an add, a
  changed address or joined accounts: tell them yourself.
- Your greeting isn't sent. Its page says so, and keeps what you save.
- Nobody can change their own email address. You can change it for a person on their edit page, where
  you may edit their account; otherwise root can.

<a id="a-greeting"></a>
## The greeting

**Edit greeting message** on the users page opens the contest's greeting: the text a new member
receives. Tick **Send greeting to new users** to use it for new members, except that board,
audit committee and staff members don't get it. The page lists the variables you can put in the
text, and shows a preview for each member. Without a greeting the tool sends its standard
invitation.

The email never contains a password. Where your text has `{{Password}}`, the email says "the one
you choose with the link below"; the tool adds the link itself, after your text. Your greeting is sent as
you wrote it also where passwords are switched off: don't mention a password in it there. Without a
greeting of your own, such a person gets the standard invitation, which doesn't.
