section: Features

- Criteria are turned off for new rounds for now: the round and jurors forms offer none, the criteria catalogue is not found, and rounds that have criteria keep them, read only; a setting turns them back on (#290).

section: Operations

- New setting `rounds.criteria.enabled` (default `false`): `true` offers criteria for new rounds again; another key under `rounds.criteria` or a value that is not true or false (HOCON also reads yes/no and on/off as true/false) fails the start (#290).
