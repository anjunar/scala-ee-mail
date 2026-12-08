package probe

final class Api:
  def kept: Int = 1
  def widened(x: Int): Long = x.toLong

trait Sealed:
  def a: Int
  def b: Int
