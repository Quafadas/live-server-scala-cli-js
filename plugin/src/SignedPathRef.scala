package mill.scalajslib.config

import mill.api.PathRef

/** A `PathRef` which changes when we say so.
  *
  * Mill's own either read all of every file, which takes seconds with large assets, or with `quick = true` compare only
  * the sizes of the files in a directory, and miss an edit which keeps a file's size.
  *
  * This lives in Mill's package because this way of making one is `private[mill]`.
  */
object SignedPathRef:
  def apply(path: os.Path, signature: Int): PathRef =
    PathRef(path, quick = true, sig = signature, revalidate = PathRef.Revalidate.Never)
end SignedPathRef
