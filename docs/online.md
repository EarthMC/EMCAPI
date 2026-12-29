# Online Players Endpoint
Accessed at https://api.earthmc.net/v4/online

Returns a JSON object with the maximum player count, the number of online players, and each player's name, UUID, and AFK status.
A player is AFK after at least five minutes of inactivity. Players that have opted themselves out of appearing in the API will not appear in the players array, but are included in the count.

Example response (GET request):

```json5
{
  "max": 800,
  "count": 1,
  "players": [
    {
      "name": "Warriorrr",
      "uuid": "e25ad129-fe8a-4306-b1af-1dee1ff59841",
      "isAfk": false
    }
  ]
}
```
