package probe

final class Api:
  def kept: Int = 1
  def removed: Int = 2
  def widened(x: Int): Int = x

trait Sealed:
  def a: Int
