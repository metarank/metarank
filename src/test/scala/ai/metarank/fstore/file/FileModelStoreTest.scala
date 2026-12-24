package ai.metarank.fstore.file

import ai.metarank.fstore.ModelStoreSuite

class FileModelStoreTest extends ModelStoreSuite with FileTest {
  override lazy val store = FileModelStore(db.hashDB("models"))
}
