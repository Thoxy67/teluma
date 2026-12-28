# Google Drive

Teluma can put its recordings, downloads and backups on a Google Drive, beside SMB and SFTP. It uses **your own Google
Cloud project**: Teluma has no server and no account at Google. The project is free, and is made once, in a browser.

## Make the project

The names of the pages may have changed since this was written.

1. Open <https://console.cloud.google.com> with the Google account whose Drive is to be used, and make a new project.
2. *APIs & Services > Library*: look for **Google Drive API** and enable it.
3. *APIs & Services > OAuth consent screen* (or *Google Auth Platform*): choose **External**, give the app a name and
   your e-mail address.
4. *Audience*: press **Publish app** ("In production"). While the project stays in "Testing", Google ends the sign-in
   after 7 days and the account has to be connected again; the account must then also be in the list of test users.
   The only right asked for (`drive.file`) is not a sensitive one, so no review by Google should be needed.
5. *Credentials* (or *Clients*) *> Create credentials > OAuth client ID*: choose **TVs and Limited Input devices**.
   Google shows a **client ID** and a **client secret**.

## Connect the account

1. In Teluma: *Settings > Recording > Google Drive*, or *Google Drive* in the folder picker.
2. Enter the client ID and the client secret, then choose *Connect*.
3. Open the address shown on a phone or a computer, and type the code. For a project of your own, Google may warn that
   the app is not verified.
4. Choose the Google Drive folder: *Recording folder*, or the folder of the backups.

## What to know

- Teluma asks for the right `drive.file`: it sees **only the files it made itself**, in a folder named `Teluma`. A backup
  put there by hand does not show in Teluma. Another device sees the same files when it uses the same project.
- A recording or a download is written on the device first and sent while it is written. A file leaves the device only
  once Drive has all of it, so a slow or cut connection loses nothing: what is left is sent later, and plays from the
  device until then. The device therefore needs free space: a long recording is cut into parts of a quarter of the free
  space at most (between 64 MB and 2 GB), which play as one.
- When Drive is full, or the account has to be connected again, a new recording goes to the device's own folder.
- A backup is sent at once, and counts as made only when Drive has all of it.
- The tokens stay on the device and are in no backup. The client ID and the client secret are settings, like the other
  service keys, and are in the backups.
- *Disconnect* ends Teluma's access. What waits to be sent stays on the device, and is sent once the account is
  connected again. The files on Drive stay there.
