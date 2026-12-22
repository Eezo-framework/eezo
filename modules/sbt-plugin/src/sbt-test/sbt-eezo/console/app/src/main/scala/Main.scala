object Main {

  /** Prints the line the console reads as a served application, so that no port is bound. It stays
    * up after that, since an exit read ahead of the line would be a failed start.
    */
  def main(args: Array[String]): Unit =
    if (new java.io.File("serve").exists) {
      println("serving on nowhere")
      System.out.flush()
      Thread.sleep(60000)
    }
}
