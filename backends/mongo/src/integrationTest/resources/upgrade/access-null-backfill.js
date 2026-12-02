const collection = 'wow_snapshot__shop__order';
db.getCollection(collection).updateMany(
  { accessNull: { $exists: false } },
  [
    {
      $set: {
        accessNull: {
          $let: {
            vars: {
              n: {
                $sortArray: {
                  input: {
                    $map: {
                      input: {
                        $filter: {
                          input: { $objectToArray: { $ifNull: ['$access', {}] } },
                          cond: {
                            $and: [
                              { $eq: ['$$this.v', null] },
                              { $not: [{ $in: ['$$this.k', ['owner', 'space']] }] },
                            ],
                          },
                        },
                      },
                      in: '$$this.k',
                    },
                  },
                  sortBy: 1,
                },
              },
            },
            in: { $cond: [{ $gt: [{ $size: '$$n' }, 0] }, '$$n', '$$REMOVE'] },
          },
        },
      },
    },
  ],
);
db.getCollection(collection).createIndex(
  { tenant_id: 1, accessNull: 1, _id: 1 },
  {
    name: 'access_null_marker',
    partialFilterExpression: { deleted: false, accessNull: { $exists: true } },
  },
);
db.wow_snapshot_table.updateOne(
  { _id: collection },
  { $set: { nulls_marked: true } },
);
